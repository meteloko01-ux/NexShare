package com.nexshare;

/** Pure bounds for the add-on torrent piece window. */
public final class TorrentPieceWindowPolicy {
    /** Bounded disk-write queue, above libtorrent's 100 MiB default. */
    public static final int MAX_QUEUED_DISK_MIB = 128;
    private static final long MIB = 1024L * 1024L;
    /** Refill the contiguous playback reserve when it falls to this level. */
    public static final long SEQUENTIAL_RESUME_AHEAD_BYTES = 256L * MIB;
    /** Return to rarest-first only after a larger continuous reserve has accumulated. */
    public static final long RAREST_FIRST_START_AHEAD_BYTES = 512L * MIB;

    private TorrentPieceWindowPolicy() { }

    /** The selected add-on file remains eligible in the background outside the boosted playback window. */
    public static boolean keepSelectedFileTailDownloadable(boolean isolatedAddon) {
        return isolatedAddon;
    }

    /** Start add-on streams sequentially to build a contiguous prefix; legacy stays unchanged. */
    public static boolean useSequentialDownload(boolean isolatedAddon) {
        return true;
    }

    /**
     * Add-on mode is adaptive: refill a contiguous reserve first, then let rarest-first
     * maximize background swarm throughput. Hysteresis prevents toggling every refresh.
     */
    public static boolean shouldUseSequentialDownload(boolean isolatedAddon,
                                                       boolean currentlySequential,
                                                       long contiguousAheadBytes) {
        if (!isolatedAddon) return true;
        long ahead = Math.max(0L, contiguousAheadBytes);
        if (currentlySequential) return ahead < RAREST_FIRST_START_AHEAD_BYTES;
        return ahead <= SEQUENTIAL_RESUME_AHEAD_BYTES;
    }

    /** The interior sentinel follows the same base priority as the selected-file tail. */
    public static boolean sentinelShouldBeDefault(boolean isolatedAddon) {
        return keepSelectedFileTailDownloadable(isolatedAddon);
    }

    /**
     * Normal downloads follow contiguous download progress. Ephemeral add-on streams follow
     * FFmpeg's actual input position, never beyond bytes that libtorrent verified contiguous.
     */
    public static long frontierBytes(boolean isolatedAddon, long contiguousBytes,
                                      long playbackReadBytes, long fileSize) {
        long size = Math.max(0L, fileSize);
        long contiguous = Math.max(0L, Math.min(size, contiguousBytes));
        if (!isolatedAddon) return contiguous;
        long read = Math.max(0L, Math.min(size, playbackReadBytes));
        return Math.min(contiguous, read);
    }
}
