package com.nexshare;

/**
 * Prevents FFmpeg from advancing far beyond the last HLS segment actually delivered
 * to the player. The limits are segment-based, so they remain meaningful when bitrate
 * changes between scenes and are independent of the disk-backed byte buffer.
 */
public final class HlsBackpressurePolicy {
    /** Keep the player within the live playlist's retained range. */
    public static final int MAX_SEGMENTS_AHEAD = 45;
    /** Resume only after the client has caught up by 15 more segments (hysteresis). */
    public static final int RESUME_AT_OR_BELOW = 30;

    private HlsBackpressurePolicy() { }

    public static int segmentLag(int highestGenerated, int lastSuccessfullyServed,
                                 int playlistFirstSegment) {
        if (highestGenerated < 0) return 0;
        int anchor = lastSuccessfullyServed >= 0
            ? lastSuccessfullyServed
            : (playlistFirstSegment >= 0 ? playlistFirstSegment - 1 : -1);
        if (lastSuccessfullyServed < 0 && playlistFirstSegment < 0) return 0;
        // -1 is a valid anchor before segment 000000 at the beginning of a fresh playlist.
        return Math.max(0, highestGenerated - anchor);
    }

    public static boolean shouldPause(int lagSegments) {
        return lagSegments >= MAX_SEGMENTS_AHEAD;
    }

    public static boolean shouldResume(int lagSegments) {
        return lagSegments <= RESUME_AT_OR_BELOW;
    }

    /** A segment advances the consumer only after the complete media object was delivered. */
    public static boolean isFullSegmentResponse(int status, long deliveredBytes, long expectedBytes) {
        return (status == 200 || status == 206)
            && expectedBytes > 0L
            && deliveredBytes == expectedBytes;
    }
}
