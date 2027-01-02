package com.nexshare;

/**
 * Pure scheduling policy for the next pieces needed by a live stream.
 * Deadlines are relative milliseconds, as required by libtorrent's set_piece_deadline API.
 */
public final class TorrentStreamingDeadlinePolicy {
    public static final int MAX_CRITICAL_PIECES = 4;
    public static final int FIRST_DEADLINE_MS = 3000;
    public static final int DEADLINE_STEP_MS = 3000;

    private TorrentStreamingDeadlinePolicy() { }

    /** Returns -1 when the piece is outside the small time-critical window. */
    public static int deadlineMillisForDistance(int missingPieceDistance) {
        if (missingPieceDistance < 0 || missingPieceDistance >= MAX_CRITICAL_PIECES) return -1;
        return FIRST_DEADLINE_MS + missingPieceDistance * DEADLINE_STEP_MS;
    }

    /** Clamp the deadline range to the selected file and torrent's final valid piece. */
    public static int deadlineRangeEnd(int firstPiece, int lastFilePiece, int torrentPieceCount) {
        if (firstPiece < 0 || lastFilePiece < firstPiece || torrentPieceCount <= 0
                || firstPiece >= torrentPieceCount) return -1;
        int maxPiece = Math.min(lastFilePiece, torrentPieceCount - 1);
        return Math.min(maxPiece, firstPiece + MAX_CRITICAL_PIECES - 1);
    }
}
