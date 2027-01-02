package com.nexshare;

/** Pure bounds for the add-on torrent piece window. */
public final class TorrentPieceWindowPolicy {
    private TorrentPieceWindowPolicy() { }

    /**
     * Normal downloads continue to follow contiguous download progress.
     * Ephemeral add-on streams follow FFmpeg's actual input position, never beyond
     * bytes that libtorrent has verified contiguous.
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
