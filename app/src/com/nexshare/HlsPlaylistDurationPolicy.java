package com.nexshare;

/** HLS playlist duration rules shared by the live server and regression tests. */
public final class HlsPlaylistDurationPolicy {
    /** Conservative fixed target for keyframe-aligned TS segments on older webOS players. */
    public static final int TARGET_DURATION_SECONDS = 10;

    private HlsPlaylistDurationPolicy() { }

    /** Reads the longest EXTINF in a media playlist. Returns 0 when no valid segment exists. */
    public static double maxSegmentDurationSeconds(String playlist) {
        if (playlist == null || playlist.isEmpty()) return 0.0;
        double max = 0.0;
        String[] lines = playlist.split("\\r?\\n");
        for (String line : lines) {
            String value = line.trim();
            if (!value.startsWith("#EXTINF:")) continue;
            int end = value.indexOf(',', 8);
            String duration = (end >= 0 ? value.substring(8, end) : value.substring(8)).trim();
            try {
                double seconds = Double.parseDouble(duration);
                if (!Double.isNaN(seconds) && !Double.isInfinite(seconds) && seconds > max) max = seconds;
            } catch (NumberFormatException ignored) { }
        }
        return max;
    }

    /** RFC 8216 compares EXTINF rounded to the nearest whole second. */
    public static boolean isTargetDurationCompliant(double maxSegmentSeconds, int targetSeconds) {
        return maxSegmentSeconds > 0.0 && targetSeconds > 0
            && Math.round(maxSegmentSeconds) <= targetSeconds;
    }
}
