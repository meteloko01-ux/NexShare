package com.nexshare;

import java.util.Locale;

/**
 * Conservative direct-delivery policy for webOS TV 22 UHD.
 * Only completed MKV/TS files are eligible for original-file HTTP Range delivery.
 * Incomplete torrents continue through the existing progressive HLS route.
 */
public final class AddonDeliveryPolicy {
    private AddonDeliveryPolicy() { }

    public static boolean isSupportedCompleteContainer(String fileName) {
        if (fileName == null) return false;
        String value = fileName.trim().toLowerCase(Locale.ROOT);
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        if (slash >= 0) value = value.substring(slash + 1);
        return value.endsWith(".mkv") || value.endsWith(".ts");
    }

    public static boolean isVerifiedComplete(boolean torrentComplete,
                                             boolean sourceExists,
                                             long diskLength,
                                             long expectedLength) {
        return torrentComplete && sourceExists && expectedLength > 0L
            && diskLength == expectedLength;
    }

    /** Reserve two source slots so a verified direct URI never removes its HLS fallback. */
    public static boolean shouldEmitDirectVariant(boolean directReady, int remainingSlots) {
        return directReady && remainingSlots >= 2;
    }

    public static boolean shouldAdvertiseDirect(String fileName,
                                                 int fileIndex,
                                                 boolean torrentComplete,
                                                 boolean sourceExists,
                                                 long diskLength,
                                                 long expectedLength) {
        return fileIndex >= 0
            && isSupportedCompleteContainer(fileName)
            && isVerifiedComplete(torrentComplete, sourceExists, diskLength, expectedLength);
    }
}
