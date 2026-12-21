# Files

- [Boot Autostart](boot-autostart.md) - How BootReceiver starts the AirPlay receiver at device boot, gated by the boot_auto_start preference and the PsdBoot native-library guard, including the first-boot case on imaged panels.
- [HLS Video Playback and Download](hls-video-playback.md) - How an AirPlay Video /play request becomes Media3 ExoPlayer playback of a URL served by the native httpd, how playback-info polling and the pending-video heuristic work, and how VideoDownloader exports the stream to an MP4 in Downloads.
- [Music Metadata and DACP Remote Control](music-metadata-and-remote-control.md) - How AirPlay music metadata (DMAP) and cover art become the Android media notification, MediaSession and in-app media3 player, how transport commands flow back to the sender over DACP, and how receiver and sender volume are kept in sync.
- [Sender Connection and Session Flow](sender-connection-and-session.md) - End-to-end flow of an AirPlay sender using this receiver. It covers mDNS advertisement, TCP connect, PIN pairing, mirror, audio and HLS video setup, the PsdLaunch rule that brings the screen to the front, and teardown when the last sender disconnects.
