package com.nexshare;

/** Pure bounds for the add-on torrent piece window. */
public final class TorrentPieceWindowPolicy {
    /** Bounded disk write queue, slightly above libtorrent's documented 100 MiB default. */
    public static final int MAX_QUEUED_DISK_MIB = 128;

    private TorrentPieceWindowPolicy() { }

    /**
     * Normal downloads continue to follow contiguous download progress.
     * Ephemeral add-on streams follow FFmpeg's actual input position, never beyond
     * bytes that libtorrent has verified contiguous.
     */
    /** The selected add-on file remains eligible in the background outside the boosted playback window. */
    public static boolean keepSelectedFileTailDownloadable(boolean isolatedAddon) {
        return isolatedAddon;
    }

    /** Add-on streaming uses rarest-first plus piece priorities; legacy downloads stay sequential. */
    public static boolean useSequentialDownload(boolean isolatedAddon) {
        return !isolatedAddon;
    }

    public static long frontierBytes(boolean isolatedAddon, long contiguousBytes,
                                      long playbackReadBytes, long fileSize) {
        long size = Math.max(0L, fileSize);
        long contiguous = Math.max(0L, Math.min(size, contiguousBytes));
        if (!isolatedAddon) return contiguous;
        long read = Math.max(0L, Math.min(size, playbackReadBytes));
        return Math.min(contiguous, read);
    }
}
