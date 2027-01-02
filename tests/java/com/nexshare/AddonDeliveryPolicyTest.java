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

        String samplePlaylist = "#EXTM3U\\n#EXT-X-TARGETDURATION:10\\n"
            + "#EXTINF:2.002,\\nseg000001.ts\\n"
            + "#EXTINF:6.006,\\nseg000002.ts\\n"
            + "#EXTINF:9.600,\\nseg000003.ts\\n";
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
        check(HlsPlaylistDurationPolicy.maxSegmentDurationSeconds("#EXTM3U\\n#EXTINF:bad,\\n") == 0.0,
            "malformed EXTINF safely ignored");
        System.out.println("PASS: completed-file and HLS duration policies");
    }
}
