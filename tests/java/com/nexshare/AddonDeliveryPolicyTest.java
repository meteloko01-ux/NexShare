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
        System.out.println("PASS: completed-file direct delivery policy");
    }
}
