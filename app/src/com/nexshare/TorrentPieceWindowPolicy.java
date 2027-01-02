package com.nexshare;

/** Pure bounds for the add-on torrent piece window. */
public final class TorrentPieceWindowPolicy {
    /** Bounded disk-write queue, above libtorrent's 100 MiB default. */
    public static final int MAX_QUEUED_DISK_MIB = 128;
    private static final long MIB = 1024L * 1024L;

    private TorrentPieceWindowPolicy() { }

    /** The selected add-on file remains eligible in the background outside the boosted playback window. */
    public static boolean keepSelectedFileTailDownloadable(boolean isolatedAddon) {
        return isolatedAddon;
    }

    /** Keep classic sequential mode for normal downloads, but not for add-on streaming. */
    public static boolean useSequentialDownload(boolean isolatedAddon) {
        return !isolatedAddon;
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
