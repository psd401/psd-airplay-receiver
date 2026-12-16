// ABOUTME: JVM unit tests for PsdConnectionLog, which turns UxPlay's log lines into one psd-airplay summary line per sender connection.
// ABOUTME: Covers step timings, end reasons, failure lines, and that a device or user name never reaches the output (FERPA).
package io.github.jqssun.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PsdConnectionLogTest {
    private val log = PsdConnectionLog()
    private val out = mutableListOf<String>()

    // UxPlay logger levels
    private val ERR = 3
    private val INFO = 6
    private val DEBUG = 7

    private fun line(at: Long, msg: String, level: Int = INFO) { out += log.onNativeLog(level, msg, at) }
    private fun accept(at: Long, socket: Int, ip: String) {
        line(at, "Accepted IPv4 client on socket $socket, port 7000")
        line(at, "Local : 192.0.2.20")
        line(at, "Remote: $ip")
    }
    private fun req(at: Long, socket: Int, method: String, url: String, protocol: String = "RTSP/1.0") =
        line(at, "httpd request received on socket $socket, connection 0, method = $method, url = $url, protocol = $protocol")
    private fun removed(at: Long, socket: Int) = line(at, "removing connection type RAOP socket $socket conn 0x7b0c0000", DEBUG)

    // a legacy-pairing mirror session as UxPlay logs it at debug level
    private fun mirrorSession(socket: Int = 41, ip: String = "192.0.2.10") {
        accept(1_000, socket, ip)
        req(1_015, socket, "GET", "/info")
        req(1_135, socket, "POST", "/pair-setup")
        req(1_495, socket, "POST", "/pair-verify")
        req(1_700, socket, "POST", "/pair-verify")
        req(1_915, socket, "POST", "/fp-setup")
        req(2_100, socket, "POST", "/fp-setup")
        req(2_515, socket, "SETUP", "rtsp://192.0.2.20/1234567890")
        line(2_516, "Client identified as User-Agent: AirPlay/695.5.1")
        log.onClientModel("iPad8,1")
        req(2_600, socket, "GET_PARAMETER", "rtsp://192.0.2.20/1234567890")
        req(2_615, socket, "RECORD", "rtsp://192.0.2.20/1234567890")
        req(2_700, socket, "SETUP", "rtsp://192.0.2.20/1234567890")
        log.onVideoFrame(3_315)
        log.onVideoFrame(3_400)
        req(8_315, socket, "POST", "/feedback")
    }

    @Test fun aMirrorSessionGivesOneSummaryLineWhenItEnds() {
        mirrorSession()
        req(61_000, 41, "TEARDOWN", "rtsp://192.0.2.20/1234567890")
        assertTrue("no line before the connection ends: $out", out.isEmpty())
        removed(61_100, 41)
        line(61_100, "Connection closed on socket 41")
        assertEquals(listOf(
            "conn client=192.0.2.10 model=iPad8,1 agent=AirPlay/695.5.1 pairing=yes first_req_ms=15 " +
                "info_ms=0 pair_setup_ms=120 pair_verify_ms=480 fp_setup_ms=900 setup_ms=1500 record_ms=1600 " +
                "video_ms=2300 reqs=12 max_gap_ms=52685 ntp_timeouts=0 errors=0 connected_s=60.1 end=teardown"
        ), out)
    }

    @Test fun stepsThatNeverHappenShowADash() {
        accept(0, 40, "192.0.2.10")
        req(30, 40, "GET", "/info")
        line(80, "client closed connection on socket 40", DEBUG)
        removed(80, 40)
        assertEquals(listOf(
            "conn client=192.0.2.10 model=unknown agent=unknown pairing=no first_req_ms=30 " +
                "info_ms=0 pair_setup_ms=- pair_verify_ms=- fp_setup_ms=- setup_ms=- record_ms=- " +
                "video_ms=- reqs=1 max_gap_ms=0 ntp_timeouts=0 errors=0 connected_s=0.1 end=closed"
        ), out)
    }

    @Test fun aRecvErrorLogsAFailureAtOnceAndEndsTheConnectionAsAnError() {
        mirrorSession()
        line(20_000, "httpd: recv error 104 on socket 41: Connection reset by peer", ERR)
        assertEquals(listOf("fail client=192.0.2.10 at_ms=19000 reason=\"recv error: Connection reset by peer\""), out)
        removed(20_000, 41)
        assertTrue(out.last(), out.last().endsWith("errors=1 connected_s=19.0 end=error"))
    }

    @Test fun aDeadConnectionEndsAsATimeout() {
        mirrorSession()
        line(70_000, "httpd closing dead connection on socket 41 after timeout_limit = 60 seconds of inactivity")
        assertEquals("fail client=192.0.2.10 at_ms=69000 reason=\"timeout\"", out.single())
        removed(70_000, 41)
        assertTrue(out.last(), out.last().endsWith(" end=timeout"))
    }

    @Test fun anErrorDuringARequestIsCountedOnThatConnection() {
        accept(0, 41, "192.0.2.10")
        req(10, 41, "POST", "/pair-verify")
        line(12, "Invalid pair-verify data", ERR)
        assertEquals("fail client=192.0.2.10 at_ms=12 reason=\"Invalid pair-verify data\"", out.single())
        line(20, "Disconnecting on software request")
        removed(20, 41)
        assertTrue(out.last(), out.last().contains(" pairing=yes "))
        assertTrue(out.last(), out.last().endsWith(" errors=1 connected_s=0.0 end=server-disconnect"))
    }

    @Test fun ntpTimeoutsCountOnTheStreamingConnection() {
        mirrorSession()
        line(9_000, "raop_ntp receive timeout (request sent 2026-12-16 08:00:00.0)", DEBUG)
        line(12_000, "raop_ntp received timeout (request sent 2026-12-16 08:00:03.0)", DEBUG)
        line(15_000, "raop_ntp receive time type_t=83 packetlen = 32, now = 1.0 t1 = 1.0, t2 = 1.0", DEBUG)
        removed(16_000, 41)
        assertTrue(out.single(), out.single().contains(" ntp_timeouts=2 "))
    }

    @Test fun aConnectionResetIsAFailureOnTheStreamingConnection() {
        mirrorSession()
        out += log.onConnectionReset(1, 9_000)
        assertEquals("fail client=192.0.2.10 at_ms=8000 reason=\"connection reset 1\"", out.single())
        removed(9_100, 41)
        assertTrue(out.last(), out.last().endsWith(" errors=1 connected_s=8.1 end=reset"))
    }

    @Test fun theStopOfTheServerEndsOpenConnections() {
        mirrorSession()
        line(9_000, "Removing connection for socket 41")
        removed(9_000, 41)
        assertTrue(out.single(), out.single().endsWith(" end=server-stop"))
    }

    @Test fun aSecondSenderTurnedAwayIsAFailure() {
        mirrorSession()
        accept(9_000, 42, "192.0.2.11")
        req(9_010, 42, "GET", "/info")
        line(9_010, "rejecting new connection request from 192.0.2.11", 4)
        assertEquals("fail client=192.0.2.11 at_ms=10 reason=\"busy: another sender is connected\"", out.single())
        removed(9_020, 42)
        assertTrue(out.last(), out.last().startsWith("conn client=192.0.2.11 "))
        assertTrue(out.last(), out.last().endsWith(" end=rejected-busy"))
    }

    @Test fun loopbackConnectionsFromTheVideoPlayerAreNotLogged() {
        accept(0, 50, "127.0.0.1")
        req(5, 50, "GET", "/master.m3u8", "HTTP/1.1")
        removed(9, 50)
        accept(0, 51, "::1")
        removed(9, 51)
        assertTrue(out.toString(), out.isEmpty())
    }

    @Test fun twoConnectionsAreTimedApart() {
        accept(0, 40, "192.0.2.10")
        accept(5, 41, "192.0.2.10")
        req(10, 40, "GET", "/info")
        req(300, 41, "POST", "/pair-setup")
        removed(400, 40)
        req(900, 41, "POST", "/pair-verify")
        removed(1_000, 41)
        assertEquals(2, out.size)
        assertTrue(out[0], out[0].contains(" first_req_ms=10 info_ms=0 pair_setup_ms=- "))
        assertTrue(out[1], out[1].contains(" first_req_ms=295 info_ms=- pair_setup_ms=0 pair_verify_ms=600 "))
    }

    @Test fun aReusedSocketClosesTheOldConnectionFirst() {
        accept(0, 41, "192.0.2.10")
        req(10, 41, "GET", "/info")
        accept(500, 41, "192.0.2.12")
        assertTrue(out.single(), out.single().startsWith("conn client=192.0.2.10 "))
        assertTrue(out.single(), out.single().endsWith(" end=unknown"))
    }

    // FERPA: iPad names often carry a student's name
    @Test fun aDeviceNameInTheInputNeverReachesTheOutput() {
        val name = "Jane Doe's iPad"
        accept(0, 41, "192.0.2.10")
        req(10, 41, "SETUP", "rtsp://192.0.2.20/1")
        line(11, "<key>name</key><string>$name</string><key>model</key><string>iPad8,1</string>", DEBUG)
        line(11, "Client identified as User-Agent: $name")
        log.onClientModel(name)
        line(12, "Client specified timingProtocol=\"$name\", but timingProtocol= NTP is required here", ERR)
        line(13, "httpd error in parsing: HPE_INVALID_METHOD\nInvalid method encountered\nGET /$name", ERR)
        line(14, "pair-setup-pin:  device_id = $name")
        out += log.onConnectionReset(2, 15)
        removed(20, 41)
        assertEquals(4, out.size)
        for (l in out) {
            assertFalse(l, l.contains("Jane"))
            assertFalse(l, l.contains("Doe"))
        }
        assertTrue(out.last(), out.last().contains(" model=unknown agent=unknown "))
    }

    @Test fun onlyTheFirstVideoFrameAfterASetupIsWanted() {
        assertFalse(log.wantsVideoFrame)
        accept(0, 41, "192.0.2.10")
        req(10, 41, "GET", "/info")
        assertFalse("no stream before SETUP", log.wantsVideoFrame)
        req(20, 41, "SETUP", "rtsp://192.0.2.20/1")
        assertTrue(log.wantsVideoFrame)
        log.onVideoFrame(30)
        assertFalse("first frame already recorded", log.wantsVideoFrame)
    }

    // only constant UxPlay error text is written; anything else could carry a name unquoted
    @Test fun anUnknownErrorLineIsWrittenWithoutItsText() {
        accept(0, 41, "192.0.2.10")
        req(10, 41, "POST", "/pair-setup")
        line(11, "client Jane Doe sent something odd", ERR)
        line(12, "rejecting request with invalid CSeq value Jane", ERR)
        assertEquals(listOf(
            "fail client=192.0.2.10 at_ms=11 reason=\"uxplay error\"",
            "fail client=192.0.2.10 at_ms=12 reason=\"rejecting request with invalid CSeq value\"",
        ), out)
    }

    @Test fun aFullTableEvictsTheOldestConnectionWithASummary() {
        for (s in 0 until 32) accept(s.toLong(), 100 + s, "192.0.2.10")
        assertTrue(out.toString(), out.isEmpty())
        accept(50, 200, "192.0.2.11")
        assertEquals(1, out.size)
        assertTrue(out.single(), out.single().endsWith(" connected_s=0.1 end=evicted"))
    }
}
