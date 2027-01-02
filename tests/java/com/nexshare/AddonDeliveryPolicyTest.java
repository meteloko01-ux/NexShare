package com.nexshare;

public final class AddonDeliveryPolicyTest {
    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
    }

    public static void main(String[] args) {
        check(AddonDeliveryPolicy.isSupportedCompleteContainer("movie.mkv"), "MKV allowed");
        check(AddonDeliveryPolicy.isSupportedCompleteContainer("/tmp/Film.TS"), "TS case insensitive");
        check(!AddonDeliveryPolicy.isSupportedCompleteContainer("movie.avi"), "AVI not auto-switched");
        check(!AddonDeliveryPolicy.isSupportedCompleteContainer("movie.m2ts"), "unverified container not auto-switched");

        check(AddonDeliveryPolicy.isVerifiedComplete(true, true, 1000L, 1000L),
            "complete exact file length");
        check(!AddonDeliveryPolicy.isVerifiedComplete(false, true, 1000L, 1000L),
            "partial torrent rejected");
        check(!AddonDeliveryPolicy.isVerifiedComplete(true, false, 1000L, 1000L),
            "missing file rejected");
        check(!AddonDeliveryPolicy.isVerifiedComplete(true, true, 999L, 1000L),
            "short file rejected");
        check(!AddonDeliveryPolicy.isVerifiedComplete(true, true, 1001L, 1000L),
            "oversized file rejected");
        check(!AddonDeliveryPolicy.isVerifiedComplete(true, true, 1000L, 0L),
            "zero expected size rejected");

        check(AddonDeliveryPolicy.shouldAdvertiseDirect("film.mkv", 3, true, true, 1000L, 1000L),
            "complete selected MKV advertised direct");
        check(!AddonDeliveryPolicy.shouldAdvertiseDirect("film.mkv", -1, true, true, 1000L, 1000L),
            "unknown file index rejected");
        check(!AddonDeliveryPolicy.shouldAdvertiseDirect("film.mkv", 3, false, true, 1000L, 1000L),
            "incomplete MKV remains HLS");
        check(!AddonDeliveryPolicy.shouldAdvertiseDirect("film.avi", 3, true, true, 1000L, 1000L),
            "unsupported AVI remains HLS");
        check(AddonDeliveryPolicy.shouldEmitDirectVariant(true, 2),
            "direct offered when there is room for direct and HLS");
        check(!AddonDeliveryPolicy.shouldEmitDirectVariant(true, 1),
            "HLS fallback preserved when only one source slot remains");
        check(!AddonDeliveryPolicy.shouldEmitDirectVariant(false, 8),
            "no direct source when file is not verified complete");

        String samplePlaylist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n"
            + "#EXTINF:2.002,\nseg000001.ts\n"
            + "#EXTINF:6.006,\nseg000002.ts\n"
            + "#EXTINF:9.600,\nseg000003.ts\n";
        check(HlsPlaylistDurationPolicy.maxSegmentDurationSeconds(samplePlaylist) == 9.6,
            "measure longest EXTINF");
        check(HlsPlaylistDurationPolicy.isTargetDurationCompliant(9.6, 10),
            "9.6 second segment fits 10 second target");
        check(HlsPlaylistDurationPolicy.isTargetDurationCompliant(10.49, 10),
            "10.49 rounds to 10 per RFC");
        check(!HlsPlaylistDurationPolicy.isTargetDurationCompliant(10.5, 10),
            "10.5 rounds to 11 and violates 10 second target");
        check(!HlsPlaylistDurationPolicy.isTargetDurationCompliant(0.0, 10),
            "empty playlist has no compliance sample");
        check(HlsPlaylistDurationPolicy.maxSegmentDurationSeconds("#EXTM3U\n#EXTINF:bad,\n") == 0.0,
            "malformed EXTINF safely ignored");
        check(HlsBackpressurePolicy.segmentLag(399, 293, 280) == 106,
            "detect producer more than 100 segments ahead");
        check(HlsBackpressurePolicy.segmentLag(44, -1, 0) == 45,
            "anchor startup lag to first playlist sequence");
        check(HlsBackpressurePolicy.segmentLag(20, -1, -1) == 0,
            "do not enforce before a playlist anchor exists");
        check(HlsBackpressurePolicy.shouldPause(45),
            "pause at configured segment lead");
        check(!HlsBackpressurePolicy.shouldPause(44),
            "do not pause below segment lead limit");
        check(HlsBackpressurePolicy.shouldResume(30),
            "resume after client catches up to hysteresis floor");
        check(!HlsBackpressurePolicy.shouldResume(31),
            "keep paused until hysteresis floor is reached");
        check(HlsBackpressurePolicy.isFullSegmentResponse(200, 4096L, 4096L),
            "full HTTP 200 segment advances client position");
        check(HlsBackpressurePolicy.isFullSegmentResponse(206, 4096L, 4096L),
            "full-range HTTP 206 segment advances client position");
        check(!HlsBackpressurePolicy.isFullSegmentResponse(206, 1024L, 4096L),
            "partial HTTP 206 does not advance whole-segment position");
        check(!HlsBackpressurePolicy.isFullSegmentResponse(499, 4096L, 4096L),
            "client disconnect does not advance position");

        check(TorrentPieceWindowPolicy.keepSelectedFileTailDownloadable(true),
            "selected add-on file tail remains downloadable in background");
        check(!TorrentPieceWindowPolicy.keepSelectedFileTailDownloadable(false),
            "background tail policy is add-on specific");
        check(!TorrentPieceWindowPolicy.useSequentialDownload(true),
            "add-on stream uses rarest-first; deadlines drive urgent pieces");
        check(TorrentPieceWindowPolicy.useSequentialDownload(false),
            "legacy download retains sequential mode");
        check(TorrentStreamingDeadlinePolicy.MAX_CRITICAL_PIECES == 4,
            "only four upcoming pieces receive deadlines");
        check(TorrentStreamingDeadlinePolicy.deadlineMillisForDistance(0) == 3000,
            "next missing piece gets a 3-second deadline");
        check(TorrentStreamingDeadlinePolicy.deadlineMillisForDistance(1) == 6000,
            "second missing piece gets a 6-second deadline");
        check(TorrentStreamingDeadlinePolicy.deadlineMillisForDistance(2) == 9000,
            "third missing piece gets a 9-second deadline");
        check(TorrentStreamingDeadlinePolicy.deadlineMillisForDistance(3) == 12000,
            "fourth missing piece gets a 12-second deadline");
        check(TorrentStreamingDeadlinePolicy.deadlineMillisForDistance(4) == -1,
            "pieces outside the urgent window have no deadline");
        check(TorrentStreamingDeadlinePolicy.deadlineRangeEnd(38, 100, 200) == 41,
            "deadline range is limited to four pieces");
        check(TorrentStreamingDeadlinePolicy.deadlineRangeEnd(199, 205, 200) == 199,
            "deadline range respects torrent piece count");
        check(TorrentStreamingDeadlinePolicy.deadlineRangeEnd(-1, 50, 200) == -1,
            "invalid first piece is rejected");
        check(TorrentPieceWindowPolicy.sentinelShouldBeDefault(true),
            "interior selected-file sentinel expects background DEFAULT priority");
        check(!TorrentPieceWindowPolicy.sentinelShouldBeDefault(false),
            "non-addon sentinel does not use add-on background rule");
        check(TorrentPieceWindowPolicy.MAX_QUEUED_DISK_MIB == 128,
            "disk queue is raised to bounded 128 MiB");
        check(TorrentPieceWindowPolicy.frontierBytes(true, 1024L, 960L, 4096L) == 960L,
            "addon playback boost follows FFmpeg read position");
        check(TorrentPieceWindowPolicy.frontierBytes(false, 1024L, 0L, 4096L) == 1024L,
            "normal downloads keep contiguous frontier behavior");
        check(TorrentPieceWindowPolicy.frontierBytes(true, 512L, 900L, 4096L) == 512L,
            "playback pointer cannot exceed verified contiguous data");
        check(TorrentPieceWindowPolicy.frontierBytes(true, 512L, 900L, 400L) == 400L,
            "playback pointer and contiguous bytes stay within file size");
        check(TorrentPieceWindowPolicy.frontierBytes(true, 512L, -10L, 4096L) == 0L,
            "negative playback position is clamped");
        System.out.println("PASS: delivery, HLS backpressure and torrent window policies");
    }
}
