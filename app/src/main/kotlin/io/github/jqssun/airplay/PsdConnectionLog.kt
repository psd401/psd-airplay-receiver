// ABOUTME: PSD district build: turns UxPlay's log lines into one psd-airplay summary line per sender connection, plus a line per failure.
// ABOUTME: Times each RTSP step from the first request so a slow network can be told from a receiver fault; never outputs a device name.
package io.github.jqssun.airplay

import java.util.Locale

/**
 * Fed from the native log callback (UxPlay at debug level, filtered in android_raop_callbacks.c) and a few
 * RAOP callbacks. Every method returns the lines to log under [TAG]; callers pass a monotonic clock in ms.
 * UxPlay's httpd runs one thread, so a request line, the handler's lines and its callbacks arrive in order.
 * Device names (FERPA: iPad names often carry a student's name) never enter: only whitelisted log lines come in,
 * an error line is written only as one of UxPlay's constant messages, and the model and agent must look like identifiers.
 */
class PsdConnectionLog {
    private class Conn(val ip: String, val acceptMs: Long) {
        var firstReqMs = -1L
        var lastReqMs = -1L
        var maxGapMs = 0L
        var reqs = 0
        val steps = LinkedHashMap<String, Long>()
        var pairing = false
        var model: String? = null
        var agent: String? = null
        var teardown = false
        var end: String? = null
        var errors = 0
        var ntpTimeouts = 0
        var videoMs = -1L
    }

    private val conns = LinkedHashMap<Int, Conn>()
    private var pendingSocket = -1
    private var pendingAcceptMs = 0L
    // socket of the request being handled, and of the latest connection that sent SETUP (the stream)
    private var currentSocket = -1
    private var streamSocket = -1

    @Volatile var wantsVideoFrame = false
        private set

    @Synchronized
    fun onNativeLog(level: Int, msg: String, nowMs: Long): List<String> {
        val text = msg.lineSequence().firstOrNull()?.trim() ?: return emptyList()
        ACCEPTED.find(text)?.let {
            pendingSocket = it.groupValues[1].toInt()
            pendingAcceptMs = nowMs
            return emptyList()
        }
        if (text.startsWith("Remote: ")) return onRemote(text.removePrefix("Remote: ").trim(), nowMs)
        REQUEST.find(text)?.let { return onRequest(it.groupValues[1].toInt(), it.groupValues[2], it.groupValues[3], nowMs) }
        REMOVING.find(text)?.let { return close(it.groupValues[1].toInt(), nowMs, null) }
        RECV_ERROR.find(text)?.let {
            val socket = it.groupValues[1].toInt()
            return fail(conns[socket], nowMs, "recv error: " + clean(it.groupValues[2]), "error")
        }
        DEAD.find(text)?.let { return fail(conns[it.groupValues[1].toInt()], nowMs, "timeout", "timeout") }
        CLIENT_CLOSED.find(text)?.let { return emptyList() }
        SERVER_STOP.find(text)?.let {
            conns[it.groupValues[1].toInt()]?.let { c -> if (c.end == null) c.end = "server-stop" }
            return emptyList()
        }
        if (text.startsWith("Disconnecting on software request")) {
            conns[currentSocket]?.let { if (it.end == null) it.end = "server-disconnect" }
            return emptyList()
        }
        if (text.startsWith("Client identified as User-Agent: ")) {
            conns[currentSocket]?.agent = identifier(text.removePrefix("Client identified as User-Agent: ").trim(), AGENT)
            return emptyList()
        }
        if (text.startsWith("rejecting new connection request from ")) {
            return fail(conns[currentSocket], nowMs, "busy: another sender is connected", "rejected-busy")
        }
        if (text.startsWith("raop_ntp receive") && text.contains("timeout")) {
            conns[streamSocket]?.let { it.ntpTimeouts++ }
            return emptyList()
        }
        if (level <= LEVEL_ERR) return fail(conns[currentSocket], nowMs, KNOWN_ERRORS.firstOrNull { text.startsWith(it) } ?: "uxplay error", null)
        return emptyList()
    }

    // from report_client_request at the first SETUP: only the model crosses JNI, never the name
    @Synchronized
    fun onClientModel(model: String?) {
        conns[currentSocket]?.model = model?.let { identifier(it.trim(), MODEL) }
    }

    @Synchronized
    fun onVideoFrame(nowMs: Long) {
        val c = conns[streamSocket]
        if (c != null && c.videoMs < 0) c.videoMs = nowMs
        wantsVideoFrame = false
    }

    @Synchronized
    fun onConnectionReset(reason: Int, nowMs: Long): List<String> =
        fail(conns[streamSocket], nowMs, "connection reset $reason", "reset")

    private fun onRemote(ip: String, nowMs: Long): List<String> {
        val socket = pendingSocket
        pendingSocket = -1
        if (socket < 0) return emptyList()
        val out = close(socket, nowMs, "unknown").toMutableList()
        // the video player's own HLS fetches come from loopback
        if (ip.startsWith("127.") || ip == "::1" || ip.startsWith("::ffff:127.")) return out
        while (conns.size >= MAX_CONNS) out += close(conns.keys.first(), nowMs, "evicted")
        conns[socket] = Conn(clean(ip), pendingAcceptMs)
        return out
    }

    private fun onRequest(socket: Int, method: String, url: String, nowMs: Long): List<String> {
        currentSocket = socket
        val c = conns[socket] ?: return emptyList()
        if (c.firstReqMs < 0) c.firstReqMs = nowMs
        if (c.lastReqMs >= 0) c.maxGapMs = maxOf(c.maxGapMs, nowMs - c.lastReqMs)
        c.lastReqMs = nowMs
        c.reqs++
        val step = when {
            method == "GET" && url.startsWith("/info") -> "info"
            method == "POST" && (url.startsWith("/pair-setup") || url == "/pair-pin-start") -> "pair_setup"
            method == "POST" && url == "/pair-verify" -> "pair_verify"
            method == "POST" && url == "/fp-setup" -> "fp_setup"
            method == "SETUP" -> "setup"
            method == "RECORD" -> "record"
            else -> null
        }
        if (step == "pair_setup" || step == "pair_verify") c.pairing = true
        if (step == "setup") {
            streamSocket = socket
            if (c.videoMs < 0) wantsVideoFrame = true
        }
        if (method == "TEARDOWN") c.teardown = true
        if (step != null && step !in c.steps) c.steps[step] = nowMs
        return emptyList()
    }

    private fun fail(c: Conn?, nowMs: Long, reason: String, end: String?): List<String> {
        if (c == null) return listOf("fail client=- reason=\"$reason\"")
        c.errors++
        if (end != null && c.end == null) c.end = end
        return listOf("fail client=${c.ip} at_ms=${nowMs - c.acceptMs} reason=\"$reason\"")
    }

    private fun close(socket: Int, nowMs: Long, fallbackEnd: String?): List<String> {
        val c = conns.remove(socket) ?: return emptyList()
        if (socket == streamSocket) { streamSocket = -1; wantsVideoFrame = false }
        if (socket == currentSocket) currentSocket = -1
        val end = c.end ?: fallbackEnd ?: if (c.teardown) "teardown" else "closed"
        fun at(ms: Long) = if (ms < 0 || c.firstReqMs < 0) "-" else (ms - c.firstReqMs).toString()
        val sb = StringBuilder("conn client=").append(c.ip)
            .append(" model=").append(c.model ?: "unknown")
            .append(" agent=").append(c.agent ?: "unknown")
            .append(" pairing=").append(if (c.pairing) "yes" else "no")
            .append(" first_req_ms=").append(if (c.firstReqMs < 0) "-" else (c.firstReqMs - c.acceptMs).toString())
        for (s in STEPS) sb.append(' ').append(s).append("_ms=").append(at(c.steps[s] ?: -1L))
        sb.append(" video_ms=").append(at(c.videoMs))
            .append(" reqs=").append(c.reqs)
            .append(" max_gap_ms=").append(c.maxGapMs)
            .append(" ntp_timeouts=").append(c.ntpTimeouts)
            .append(" errors=").append(c.errors)
            .append(" connected_s=").append(String.format(Locale.US, "%.1f", (nowMs - c.acceptMs) / 1000.0))
            .append(" end=").append(end)
        return listOf(sb.toString())
    }

    companion object {
        const val TAG = "psd-airplay"
        private const val LEVEL_ERR = 3
        private const val MAX_CONNS = 32
        private val STEPS = listOf("info", "pair_setup", "pair_verify", "fp_setup", "setup", "record")
        private val ACCEPTED = Regex("""^Accepted \S+ client on socket (\d+)""")
        private val REQUEST = Regex("""^httpd request received on socket (\d+), connection \d+, method = (\S+), url = (\S*), protocol""")
        private val REMOVING = Regex("""^removing connection type \S+ socket (\d+)""")
        private val RECV_ERROR = Regex("""^httpd: recv error -?\d+ on socket (\d+): (.*)$""")
        private val DEAD = Regex("""^httpd closing dead connection on socket (\d+)""")
        private val CLIENT_CLOSED = Regex("""^client closed connection on socket (\d+)""")
        private val SERVER_STOP = Regex("""^Removing connection for socket (\d+)""")
        // Apple hardware ids (iPad8,1, MacBookPro18,3) and sender versions (AirPlay/695.5.1)
        private val MODEL = Regex("""^[A-Za-z]+\d+,\d+$""")
        private val AGENT = Regex("""^[A-Za-z]+/\d[\d.]*$""")

        // UxPlay error messages whose text up to here is constant; any other error line is written as "uxplay error"
        private val KNOWN_ERRORS = listOf(
            "Invalid pair-setup data", "Invalid pair-verify data", "Incorrect pair-verify signature",
            "Error initializing pair-verify handshake", "Error getting ECDH public key", "Error getting ED25519 signature",
            "Invalid fp-setup data length", "Client Authentication Failure", "pair-pin-setup (step 3): client authentication failed",
            "Mirroring not initialized at SETUP", "RAOP not initialized at SETUP", "httpd error in sending data",
            "httpd error in parsing", "raop_ntp error sending request", "failed to set video codec",
            "invalid video codec change", "rejecting request with overlong headers", "rejecting request with invalid CSeq value",
        )

        private fun identifier(s: String, pattern: Regex): String? = if (pattern.matches(s)) s else null

        // first line, nothing from a quote or '=' on (UxPlay puts variable values there), plain characters only
        private fun clean(s: String): String {
            var t = s.lineSequence().firstOrNull() ?: ""
            val cut = t.indexOfFirst { it == '"' || it == '=' || it == '\'' }
            if (cut >= 0) t = t.substring(0, cut)
            t = t.filter { it.isLetterOrDigit() && it.code < 128 || it in " .,:;/()_-" }.trim().trimEnd(',', ':', ';')
            return if (t.length > 120) t.substring(0, 120) else t
        }
    }
}
