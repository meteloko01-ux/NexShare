package com.nexshare;

import android.content.Context;
import android.os.Environment;
import android.os.StatFs;
import android.util.Log;

import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.AlertListener;
import org.libtorrent4j.AnnounceEntry;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.Vectors;
import org.libtorrent4j.alerts.Alert;
import org.libtorrent4j.alerts.AlertType;
import org.libtorrent4j.alerts.HashFailedAlert;
import org.libtorrent4j.alerts.PieceFinishedAlert;
import org.libtorrent4j.alerts.SaveResumeDataAlert;
import org.libtorrent4j.alerts.TorrentAlert;
import org.libtorrent4j.Priority;
import org.libtorrent4j.PartialPieceInfo;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.Sha1Hash;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;
import org.libtorrent4j.swig.byte_vector;
import org.libtorrent4j.swig.file_progress_flags_t;
import org.libtorrent4j.swig.libtorrent;
import org.libtorrent4j.swig.settings_pack;
import org.libtorrent4j.swig.torrent_flags_t;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** BitTorrent downloads (magnet links and .torrent files) on top of libtorrent4j. */
public class TorrentEngine {

    public static final int MAX_QUEUED_DISK_MIB = TorrentPieceWindowPolicy.MAX_QUEUED_DISK_MIB;
    private static final long MIB = 1024L * 1024L;

    private final SessionManager session;
    private final File torrentDir;
    // App-private files are deleted by Android when the isolated test APK is uninstalled.
    // Keep a second copy of metainfo beside the user's NexShare downloads so completed
    // torrents can be recognized and rechecked after a test-app reinstall.
    private final File sharedTorrentDir;
    private final Set<String> pendingMetadataSaves =
        Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final ConcurrentHashMap<String, PieceEventHistory> pieceEventHistory =
        new ConcurrentHashMap<>();

    public TorrentEngine(Context ctx) throws IOException {
        torrentDir = new File(ctx.getFilesDir(), "torrents");
        torrentDir.mkdirs();
        sharedTorrentDir = new File(new File(Environment.getExternalStorageDirectory(),
            "Download/NexShare"), ".nexshare/torrents");
        try { sharedTorrentDir.mkdirs(); } catch (Throwable ignored) { }
        SettingsPack sp = new SettingsPack();
        // Phones usually have one Wi-Fi/5G link, not a desktop swarm. These values keep the
        // engine responsive while giving a single stream enough peers to fill that link.
        // Slightly widen swarm capacity for a selected UHD stream without unbounded mobile resource use.
        sp.activeDownloads(8);
        sp.activeSeeds(4);
        sp.activeLimit(20);
        sp.activeTrackerLimit(60);
        sp.activeDhtLimit(120);
        sp.activeLsdLimit(60);
        sp.connectionsLimit(600);
        sp.maxPeerlistSize(2000);
        // The previous 64 MiB cap could pause peer reads while the disk thread caught up.
        // 128 MiB gives the Android storage layer a larger but still bounded burst queue.
        sp.maxQueuedDiskBytes((int) (MAX_QUEUED_DISK_MIB * MIB));
        sp.sendBufferWatermark(1024 * 1024);
        sp.setEnableDht(true);
        sp.setEnableLsd(true);
        sp.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true);
        sp.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true);
        sp.setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), true);
        sp.setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), true);
        sp.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true);
        sp.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true);
        sp.setBoolean(settings_pack.bool_types.prefer_udp_trackers.swigValue(), true);
        sp.setBoolean(settings_pack.bool_types.dht_aggressive_lookups.swigValue(), true);
        // Do not shorten request/piece timeouts. On a mobile swarm that makes peers drop
        // healthy but slow pieces, which leaves the stream file stuck at 0% and shows up as
        // a playback error in Nuvio. Connect/tracker timeouts stay moderate.
        sp.setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 10);
        sp.setInteger(settings_pack.int_types.tracker_completion_timeout.swigValue(), 5);
        sp.setInteger(settings_pack.int_types.unchoke_slots_limit.swigValue(), 20);
        session = new SessionManager(false);
        session.start(new SessionParams(sp));
        session.addListener(new AlertListener() {
            @Override public int[] types() {
                return new int[] {
                    AlertType.METADATA_RECEIVED.swig(),
                    AlertType.PIECE_FINISHED.swig(),
                    AlertType.HASH_FAILED.swig(),
                    AlertType.SAVE_RESUME_DATA.swig(),
                    AlertType.SAVE_RESUME_DATA_FAILED.swig()
                };
            }

            @Override public void alert(Alert<?> alert) {
                try {
                    if (alert.type() == AlertType.METADATA_RECEIVED) {
                        TorrentHandle h = ((TorrentAlert<?>) alert).handle();
                        if (h != null && h.isValid()) {
                            String hash = h.infoHash().toHex();
                            if (pendingMetadataSaves.add(hash)) {
                                h.saveResumeData(TorrentHandle.SAVE_INFO_DICT);
                            }
                        }
                    } else if (alert.type() == AlertType.PIECE_FINISHED) {
                        PieceFinishedAlert a = (PieceFinishedAlert) alert;
                        recordPieceEvent(a.handle(), "piece_finished", a.pieceIndex());
                    } else if (alert.type() == AlertType.HASH_FAILED) {
                        HashFailedAlert a = (HashFailedAlert) alert;
                        recordPieceEvent(a.handle(), "hash_failed", a.pieceIndex());
                    } else if (alert.type() == AlertType.SAVE_RESUME_DATA) {
                        AddTorrentParams params = ((SaveResumeDataAlert) alert).params();
                        String hash = params.getInfoHashes().getBest().toHex();
                        if (pendingMetadataSaves.remove(hash)) {
                            byte_vector encoded = libtorrent.write_torrent_file_buf_ex(params.swig());
                            persistTorrentMetadata(hash, Vectors.byte_vector2bytes(encoded));
                        }
                    } else if (alert.type() == AlertType.SAVE_RESUME_DATA_FAILED) {
                        TorrentHandle h = ((TorrentAlert<?>) alert).handle();
                        if (h != null && h.isValid()) pendingMetadataSaves.remove(h.infoHash().toHex());
                    }
                } catch (Throwable e) {
                    Log.w("NexShareTorrent", "could not persist magnet metadata: " + e.getMessage());
                }
            }
        });
        session.startDht();
    }

    private static final class PieceEvent {
        final String type;
        final int piece;
        final long at;
        PieceEvent(String type, int piece, long at) {
            this.type = type; this.piece = piece; this.at = at;
        }
    }

    private static final class PieceEventHistory {
        private final java.util.ArrayDeque<PieceEvent> recent = new java.util.ArrayDeque<>();
        private int finishedTotal;
        private int hashFailedTotal;
        synchronized void add(String type, int piece) {
            if ("piece_finished".equals(type)) finishedTotal++;
            else if ("hash_failed".equals(type)) hashFailedTotal++;
            recent.addLast(new PieceEvent(type, piece, System.currentTimeMillis()));
            while (recent.size() > 48) recent.removeFirst();
        }
        synchronized org.json.JSONObject snapshot(int firstPiece, int frontierPiece) {
            org.json.JSONObject out = new org.json.JSONObject();
            org.json.JSONArray events = new org.json.JSONArray();
            int firstFinished = 0, firstHashFailed = 0;
            int frontierFinished = 0, frontierHashFailed = 0;
            try {
                out.put("pieceFinishedTotal", finishedTotal);
                out.put("hashFailedTotal", hashFailedTotal);
                for (PieceEvent e : recent) {
                    org.json.JSONObject item = new org.json.JSONObject();
                    item.put("type", e.type);
                    item.put("piece", e.piece);
                    item.put("at", e.at);
                    events.put(item);
                    if (e.piece == firstPiece) {
                        if ("piece_finished".equals(e.type)) firstFinished++;
                        else if ("hash_failed".equals(e.type)) firstHashFailed++;
                    }
                    if (e.piece == frontierPiece) {
                        if ("piece_finished".equals(e.type)) frontierFinished++;
                        else if ("hash_failed".equals(e.type)) frontierHashFailed++;
                    }
                }
                out.put("firstPieceFinishedRecent", firstFinished);
                out.put("firstPieceHashFailedRecent", firstHashFailed);
                out.put("frontierPieceFinishedRecent", frontierFinished);
                out.put("frontierPieceHashFailedRecent", frontierHashFailed);
                out.put("recent", events);
            } catch (Exception ignored) { }
            return out;
        }
    }

    private void recordPieceEvent(TorrentHandle handle, String type, int piece) {
        if (handle == null || !handle.isValid()) return;
        try {
            String hash = handle.infoHash().toHex();
            PieceEventHistory history = pieceEventHistory.get(hash);
            if (history == null) {
                history = new PieceEventHistory();
                PieceEventHistory previous = pieceEventHistory.putIfAbsent(hash, history);
                if (previous != null) history = previous;
            }
            history.add(type, piece);
            if (pieceEventHistory.size() > 128) {
                for (String key : pieceEventHistory.keySet()) {
                    if (pieceEventHistory.size() <= 96) break;
                    if (!key.equals(hash)) pieceEventHistory.remove(key);
                }
            }
        } catch (Throwable ignored) { }
    }

    /** Info-hash of a magnet or .torrent, without adding it to the session. */
    String hashOf(String magnet, byte[] torrentFile) {
        try {
            if (magnet != null) {
                return AddTorrentParams.parseMagnetUri(magnet).getInfoHashes().getBest().toHex();
            }
            return new TorrentInfo(torrentFile).infoHash().toHex();
        } catch (Throwable e) {
            return null;
        }
    }

    void add(DownloadManager.Task t, String magnet, byte[] torrentFile, File dir) throws IOException {
        try {
            if (magnet != null) {
                AddTorrentParams p = AddTorrentParams.parseMagnetUri(magnet);
                t.hash = p.getInfoHashes().getBest().toHex();
                String dn = p.getName();
                if (dn != null && !dn.isEmpty()) t.name = dn;
                File savedMetadata = findTorrentMetadata(t.hash);
                if (savedMetadata.isFile()) {
                    TorrentInfo ti = new TorrentInfo(savedMetadata);
                    if (t.hash.equalsIgnoreCase(ti.infoHash().toHex())) {
                        t.name = ti.name();
                        t.total = ti.totalSize();
                        // Re-add using the saved info dictionary. libtorrent can now recheck
                        // existing files in Download/NexShare without another metadata lookup.
                        session.download(ti, dir, null, null, null, metadataFlags());
                    } else {
                        session.download(magnet, dir, metadataFlags());
                    }
                } else {
                    // Metadata only by default: no payload is fetched before file selection.
                    session.download(magnet, dir, metadataFlags());
                }
            } else {
                TorrentInfo ti = new TorrentInfo(torrentFile);
                t.hash = ti.infoHash().toHex();
                t.name = ti.name();
                t.total = ti.totalSize();
                persistTorrentMetadata(t.hash, torrentFile);
                // Start held for a moment: refresh()/applyPriority() releases the payload as
                // soon as the picker decision is known, so a paused add cannot sneak bytes in
                // between session.download() and the pause.
                session.download(ti, dir, null, null, null, metadataFlags());
            }
        } catch (Throwable e) {
            throw new IOException("invalid torrent: " + e.getMessage());
        }
    }

    /** Re-adds torrents saved in the task list after the app restarts. */
    void restore(Collection<DownloadManager.Task> tasks) {
        for (DownloadManager.Task t : tasks) {
            if (!t.type.equals("torrent") || t.hash == null) continue;
            try {
                File f = findTorrentMetadata(t.hash);
                File dir = new File(t.dest);
                // A torrent waiting for the user's file selection must not start fetching
                // payload after a restart either; metadata-only until the picker confirms.
                boolean hold = t.awaitingSelection && t.selected == null;
                if (f.exists()) {
                    if (hold) session.download(new TorrentInfo(f), dir, null, null, null, metadataFlags());
                    else session.download(new TorrentInfo(f), dir);
                } else if (t.url.startsWith("magnet:")) {
                    session.download(t.url, dir, metadataFlags());
                }
                TorrentHandle h = handle(t);
                if (h != null && h.isValid()) {
                    if (hold) {
                        // A held torrent must keep fetching metadata after a restart, never
                        // inherit a stale "paused" status that would leave the picker empty.
                        t.status = "metadata";
                        prepareMetadata(t);
                    } else if (t.status.equals("paused") || t.status.equals("done")) {
                        pauseHandle(h);
                    } else {
                        applyPriority(t);
                    }
                }
            } catch (Throwable e) {
                t.status = "error";
                t.error = e.getMessage();
            }
        }
    }

    private static final long SPACE_LOW = 2L * 1024 * 1024 * 1024;
    private static final long SPACE_HIGH = 3L * 1024 * 1024 * 1024;
    private long lastSpaceCheck;

    /** Free bytes on the volume that holds a path, or -1 when unknown. */
    public static long freeSpace(File dir) {
        if (dir == null) return -1;
        try {
            StatFs st = new StatFs(dir.getAbsolutePath());
            return st.getAvailableBytes();
        } catch (Throwable e) {
            try { return dir.getUsableSpace(); } catch (Throwable e2) { return -1; }
        }
    }

    public static long totalSpace(File dir) {
        if (dir == null) return -1;
        try {
            StatFs st = new StatFs(dir.getAbsolutePath());
            return st.getTotalBytes();
        } catch (Throwable e) {
            try { return dir.getTotalSpace(); } catch (Throwable e2) { return -1; }
        }
    }

    private static boolean isActive(String status) {
        return "downloading".equals(status) || "metadata".equals(status) || "checking".equals(status);
    }

    /**
     * Stops downloading before the phone runs out of space, and resumes by itself once the
     * space is freed (the PC purges the files it already has).
     */
    private void checkSpace(Collection<DownloadManager.Task> tasks) {
        long now = System.currentTimeMillis();
        if (now - lastSpaceCheck < 5000) return;
        lastSpaceCheck = now;
        for (DownloadManager.Task t : tasks) {
            if (!t.type.equals("torrent")) continue;
            long free = freeSpace(new File(t.dest));
            if (free < 0) continue;
            TorrentHandle h = handle(t);
            if (h == null || !h.isValid()) continue;
            if (free < SPACE_LOW && !t.spacePaused && isActive(t.status)) {
                try { h.pause(); } catch (Throwable ignored) { }
                t.status = "paused";
                t.speed = t.upSpeed = 0;
                t.spacePaused = true;
                t.error = "Pouco espaço no celular (" + (free / (1024L * 1024L * 1024L))
                    + " GB livres). Transfira para o PC e apague para liberar.";
            } else if (free > SPACE_HIGH && t.spacePaused) {
                try { h.resume(); } catch (Throwable ignored) { }
                t.status = "downloading";
                t.spacePaused = false;
                t.error = null;
            }
        }
    }

    /**
     * Forgets a file that is already safe on the PC: removes it from the selection, tells
     * libtorrent to ignore it (so it is never downloaded again) and deletes it from disk.
     * This is what makes a torrent bigger than the phone's free space possible.
     */
    public boolean purgeFile(DownloadManager.Task t, int fileIndex) {
        if (t == null) return false;
        TorrentHandle h = handle(t);
        if (h == null || !h.isValid()) return false;
        TorrentInfo ti = h.torrentFile();
        if (ti == null) return false;
        FileStorage fs = ti.files();
        if (fileIndex < 0 || fileIndex >= fs.numFiles()) return false;
        boolean[] want = wantedMask(t, fs.numFiles());
        java.util.List<Integer> keep = new java.util.ArrayList<>();
        for (int i = 0; i < fs.numFiles(); i++) {
            if (i == fileIndex) continue;
            if (want == null || want[i]) keep.add(i);
        }
        int[] ids = new int[keep.size()];
        for (int k = 0; k < ids.length; k++) ids[k] = keep.get(k);
        t.selected = ids;
        t.selectionApplied = false;
        t.prioApplied = false;
        applyPriority(t);
        File f = new File(t.dest, fs.filePath(fileIndex));
        for (int attempt = 0; attempt < 4; attempt++) {
            try { Thread.sleep(200); } catch (InterruptedException ignored) { }
            if (!f.exists()) return true;
            if (f.delete()) return true;
        }
        return !f.exists();
    }

    synchronized void refresh(Collection<DownloadManager.Task> tasks) {
        checkSpace(tasks);
        for (DownloadManager.Task t : tasks) {
            if (!t.type.equals("torrent")) continue;
            TorrentHandle h = handle(t);
            if (h == null) {
                t.speed = t.upSpeed = 0;
                continue;
            }
            try {
                TorrentStatus s = h.status();
                boolean choose = t.awaitingSelection && t.selected == null;
                if (s.hasMetadata()) {
                    t.name = s.name();
                    t.total = choose ? s.total() : s.totalWanted();
                    // Selection/streaming priorities requested before metadata arrived are applied now.
                    if (!t.selectionApplied || !t.prioApplied) applyPriority(t);
                }
                t.done = s.totalWantedDone();
                t.speed = s.downloadPayloadRate();
                t.upSpeed = s.uploadPayloadRate();
                t.peers = s.numPeers();
                t.seeds = s.numSeeds();
                if (s.errorCode() != null && s.errorCode().isError()) {
                    t.status = "error";
                    t.error = s.errorCode().getMessage();
                    continue;
                }
                if (choose) {
                    // Held for the file picker: metadata is there, payload is not downloaded.
                    t.status = s.hasMetadata() ? "choose" : "metadata";
                    t.speed = t.upSpeed = 0;
                    continue;
                }
                if (t.status.equals("paused") || t.status.equals("done")) {
                    t.speed = t.upSpeed = 0;
                    continue;
                }
                switch (s.state()) {
                    case DOWNLOADING_METADATA: t.status = "metadata"; break;
                    case CHECKING_FILES:
                    case CHECKING_RESUME_DATA: t.status = "checking"; break;
                    case FINISHED:
                    case SEEDING: t.status = "seeding"; break;
                    default: t.status = "downloading";
                }
                // Keep pieces at the current playback frontier ahead of later pieces.
                if (t.priorityFile >= 0) prioritizeStreamingWindow(t, h);
            } catch (Throwable ignored) { }
        }
    }

    /** Lists all files inside a torrent with individual progress for Debrid streaming. */
    public java.util.List<org.json.JSONObject> listFiles(DownloadManager.Task t) {
        TorrentHandle h = handle(t);
        if (h == null || !h.isValid()) return java.util.Collections.emptyList();
        TorrentInfo ti = h.torrentFile();
        if (ti == null) return java.util.Collections.emptyList();
        FileStorage fs = ti.files();
        long[] progress = fileProgressOf(h, fs.numFiles());
        boolean[] want = wantedMask(t, fs.numFiles());
        java.util.List<org.json.JSONObject> list = new java.util.ArrayList<>();
        String dest = t.dest;
        for (int i = 0; i < fs.numFiles(); i++) {
            org.json.JSONObject o = new org.json.JSONObject();
            try {
                o.put("id", i);
                o.put("name", fs.fileName(i));
                String rel = fs.filePath(i);
                o.put("path", rel);
                long sz = fs.fileSize(i);
                o.put("size", sz);
                long done = (progress != null && i < progress.length) ? progress[i] : 0;
                o.put("done", done);
                o.put("progress", sz > 0 ? Math.min(100.0, (done * 100.0) / sz) : 0);
                o.put("selected", want == null || want[i] ? 1 : 0);
                o.put("startPiece", fs.pieceIndexAtFile(i));
                o.put("endPiece", fs.lastPieceIndexAtFile(i));
                o.put("fullPath", new File(dest, rel).getAbsolutePath());
                list.add(o);
            } catch (Exception ignored) { }
        }
        return list;
    }

    /** Adds fallback tracker URLs to an existing addon torrent and nudges DHT discovery. */
    public synchronized void ensureTrackers(DownloadManager.Task t, Collection<String> urls) {
        TorrentHandle h = handle(t);
        if (h == null || !h.isValid() || urls == null || urls.isEmpty()) return;
        try {
            Set<String> present = new HashSet<>();
            for (AnnounceEntry entry : h.trackers()) present.add(entry.url());
            boolean added = false;
            for (String url : urls) {
                if (url == null || url.trim().isEmpty() || !present.add(url)) continue;
                h.addTracker(new AnnounceEntry(url));
                added = true;
            }
            if (added) h.forceReannounce();
            h.forceDHTAnnounce();
        } catch (Throwable e) {
            Log.w("NexShareTorrent", "tracker refresh failed: " + e.getMessage());
        }
    }

    /** Number of trackers actually attached to the native torrent handle. */
    public int trackerCount(DownloadManager.Task t) {
        TorrentHandle h = handle(t);
        if (h == null || !h.isValid()) return 0;
        try { return h.trackers().size(); } catch (Throwable ignored) { return 0; }
    }

    /** Prioritizes the biggest video file as soon as metadata arrives (best guess for streaming). */
    public void autoPrioritize(DownloadManager.Task t) {
        if (t == null) return;
        t.priorityFile = AUTO_STREAM;
        t.prioApplied = false;
        applyPriority(t);
    }

    /** Prioritizes a specific file for instant sequential streaming. */
    public void prioritizeFile(DownloadManager.Task t, int fileIndex) {
        prioritizeFile(t, fileIndex, false);
    }

    /**
     * Prioritizes a file for streaming. When confirm is true (the Torrent Player's play
     * button or a direct PC download), it also releases the metadata-only hold and selects
     * just that file. Merely previewing a file in the picker does not start a payload.
     */
    public synchronized void prioritizeFile(DownloadManager.Task t, int fileIndex, boolean confirm) {
        if (t == null) return;
        int oldPriority = t.priorityFile;
        boolean oldAwaiting = t.awaitingSelection;
        int[] oldSelection = t.selected == null ? null : t.selected.clone();
        t.priorityFile = Math.max(0, fileIndex);
        if (confirm) {
            // A play/PC action downloads this file, not a whole season pack. Addon playback
            // always narrows to exactly one file. Do it in this same operation so the caller
            // does not need a preceding setSelection() and a second native prioritizeFiles().
            if (t.selected == null || t.awaitingSelection || t.fromAddon) {
                t.selected = new int[]{t.priorityFile};
            }
            t.awaitingSelection = false;
        }
        if (t.selected != null && !contains(t.selected, t.priorityFile)) {
            // Playing a file the user did not select: make sure it downloads too.
            int[] grown = java.util.Arrays.copyOf(t.selected, t.selected.length + 1);
            grown[grown.length - 1] = t.priorityFile;
            java.util.Arrays.sort(grown);
            t.selected = grown;
        }
        // The Torrent Player calls debrid/prioritize and then live/start for the same file.
        // Reapplying identical priorities destroys and recreates the native part file while
        // its disk thread is ticking; that race aborts the process. Only touch the native
        // handle when the requested selection really changed.
        boolean changed = oldPriority != t.priorityFile || oldAwaiting != t.awaitingSelection
            || !sameSelection(oldSelection, t.selected);
        if (!changed && t.prioApplied && t.selectionApplied) return;
        t.selectionApplied = false;
        t.prioApplied = false;
        applyPriority(t);
    }

    /**
     * Chooses which files of the torrent to download.
     * null = everything, empty array = nothing, otherwise the 0-based file indices.
     */
    public synchronized void setSelection(DownloadManager.Task t, int[] indices) {
        if (t == null) return;
        int[] oldSelection = t.selected == null ? null : t.selected.clone();
        boolean oldAwaiting = t.awaitingSelection;
        if (indices == null) {
            t.selected = null;
        } else {
            int[] copy = indices.clone();
            java.util.Arrays.sort(copy);
            t.selected = copy;
        }
        t.awaitingSelection = false;
        if (!oldAwaiting && sameSelection(oldSelection, t.selected) && t.prioApplied && t.selectionApplied) {
            return;
        }
        t.selectionApplied = false;
        t.prioApplied = false;
        applyPriority(t);
    }

    /** Restores a normal (non streaming) file selection: every file at default priority. */
    public void clearPriority(DownloadManager.Task t) {
        if (t == null) return;
        t.priorityFile = NO_STREAM;
        setSelection(t, null);
    }

    private static boolean contains(int[] arr, int value) {
        for (int i : arr) if (i == value) return true;
        return false;
    }

    private static boolean sameSelection(int[] a, int[] b) {
        if (a == null || b == null) return a == b;
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    private static boolean[] wantedMask(DownloadManager.Task t, int count) {
        if (t.selected == null) return null;
        boolean[] want = new boolean[count];
        for (int i : t.selected) {
            if (i >= 0 && i < count) want[i] = true;
        }
        return want;
    }

    /** Applies the current selection + streaming file to libtorrent. Safe to call repeatedly. */
    private synchronized void applyPriority(DownloadManager.Task t) {
        if (t == null) return;
        TorrentHandle h = handle(t);
        if (h == null) return;
        try {
            TorrentInfo ti = h.torrentFile();
            if (ti == null) return; // metadata still loading; refresh() retries
            FileStorage fs = ti.files();
            int n = fs.numFiles();
            boolean[] want = wantedMask(t, n);

            if (t.awaitingSelection && t.selected == null) {
                // Picker/addon has not decided yet. DEFAULT_DONT_DOWNLOAD already holds the
                // payload, so do NOT call prioritizeFiles here: every extra native priority
                // update destroys and recreates the part file, and libtorrent4j 2.1.0-39 has a
                // data race there that aborts the whole process. One priority update when the
                // user actually chooses the file is much safer.
                h.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
                h.setFlags(TorrentFlags.DEFAULT_DONT_DOWNLOAD);
                h.setFlags(TorrentFlags.AUTO_MANAGED);
                h.resume();
                t.prioApplied = true;
                t.selectionApplied = true;
                t.total = ti.totalSize();
                return;
            }
            // The selection is known now: allow payload downloads again.
            h.unsetFlags(TorrentFlags.DEFAULT_DONT_DOWNLOAD);

            int stream = t.priorityFile;
            if (stream == AUTO_STREAM || (want != null && stream >= 0 && stream < n && !want[stream])) {
                stream = pickStreamFile(fs, want);
            }
            if (stream >= n) stream = NO_STREAM;
            if (want != null && stream >= 0 && !want[stream]) stream = NO_STREAM;

            boolean any = false;
            if (want == null) {
                any = n > 0;
            } else {
                for (boolean b : want) if (b) { any = true; break; }
            }

            if (!any) {
                // Nothing to download: ignore every file and stop prioritising.
                h.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
                Priority[] none = new Priority[n];
                for (int i = 0; i < n; i++) none[i] = Priority.IGNORE;
                h.prioritizeFiles(none);
                t.prioApplied = true;
                t.selectionApplied = true;
                t.total = 0;
                return;
            }

            if (stream >= 0 && stream < n) {
                // Add-on streaming uses rarest-first for the selected file's background.
                // The urgent frontier is handled with time-critical piece deadlines below.
                if (TorrentPieceWindowPolicy.useSequentialDownload(t.fromAddon && t.ephemeral)) {
                    h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
                } else {
                    h.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
                }
            } else {
                // Normal whole-torrent/file downloads retain the existing sequential behavior.
                h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
            }

            Priority[] prios = new Priority[n];
            for (int i = 0; i < n; i++) {
                if (want != null && !want[i]) prios[i] = Priority.IGNORE;
                else prios[i] = Priority.DEFAULT;
            }
            // File-priority changes reset piece priorities; the playback window must be rebuilt.
            if (t.fromAddon && t.ephemeral) t.addonPieceIsolationDirty = true;
            h.prioritizeFiles(prios);
            t.prioApplied = true;
            t.selectionApplied = true;
            if (stream >= 0 && stream < n) {
                prioritizeStreamingWindow(t, h);
            }
        } catch (Throwable ignored) { }
    }

    /**
     * Prioritize a bounded window beginning at the first missing piece of the selected file.
     * Libtorrent's file-level priority applies equally to every piece in that file; assigning
     * piece priorities separately gives the start of the media a real advantage over its tail.
     */
    private synchronized void prioritizeStreamingWindow(DownloadManager.Task t, TorrentHandle h) {
        if (t == null || h == null || t.priorityFile < 0) return;
        try {
            TorrentInfo ti = h.torrentFile();
            if (ti == null) return;
            FileStorage fs = ti.files();
            int file = t.priorityFile;
            if (file >= fs.numFiles()) return;
            int first = fs.pieceIndexAtFile(file);
            int last = fs.lastPieceIndexAtFile(file);
            int pieceLength = ti.pieceLength();
            long size = fs.fileSize(file);
            if (first < 0 || last < first || pieceLength <= 0 || size <= 0) return;

            boolean isolate = t.fromAddon && t.ephemeral;
            long fileOffset = fs.fileOffset(file);
            long contiguous = Math.min(fileContiguous(t, file), size);
            // The picker window begins at the next missing, hash-verified contiguous byte.
            // FFmpeg's pipe position can lag slightly and must not prioritize old pieces again.
            long schedulingPosition = contiguous;
            long absoluteFrontier = Math.min(fileOffset + schedulingPosition, fileOffset + size - 1);
            int frontier = (int) (absoluteFrontier / pieceLength);
            frontier = Math.max(first, Math.min(last, frontier));

            // This is the boosted playback-priority window, not a download cap: the rest of
            // the selected file remains at DEFAULT priority and continues in the background.
            // Bound the boosted area by bytes because piece sizes vary.
            int windowPieces = 64;
            if (isolate) {
                long wanted = (64L * 1024L * 1024L + pieceLength - 1L) / pieceLength;
                windowPieces = (int) Math.max(2L, Math.min(64L, wanted));
            }
            int end = (int) Math.min((long) last, (long) frontier + windowPieces - 1L);

            boolean needsIsolation = isolate && (!t.addonPieceIsolationReady
                || t.addonPieceIsolationDirty || t.addonPieceIsolationFile != file);

            // Use an interior piece immediately after the boosted window as the sentinel.
            // It must retain the selected-file background priority (DEFAULT) while other
            // torrent files stay ignored. The final file piece can overlap the next file,
            // so it is not a reliable sentinel.
            int isolationSentinelPiece = end + 1;
            boolean hasIsolationSentinel = isolate && isolationSentinelPiece < last;
            Priority isolationSentinelPriority = hasIsolationSentinel
                ? h.piecePriority(isolationSentinelPiece) : null;
            t.addonPieceIsolationSentinelPiece = hasIsolationSentinel
                ? isolationSentinelPiece : -1;
            t.addonPieceIsolationSentinelPriority = hasIsolationSentinel
                ? String.valueOf(isolationSentinelPriority) : "not_available";
            boolean unexpectedIsolationReset = false;
            Priority expectedSentinelPriority = TorrentPieceWindowPolicy.keepSelectedFileTailDownloadable(isolate)
                ? Priority.DEFAULT : Priority.IGNORE;
            if (isolate && !needsIsolation && hasIsolationSentinel
                    && isolationSentinelPriority != expectedSentinelPriority) {
                needsIsolation = true;
                unexpectedIsolationReset = true;
            }

            if (needsIsolation) {
                if (unexpectedIsolationReset) {
                    t.addonPieceIsolationResetCount++;
                    t.addonPieceIsolationLastResetAt = System.currentTimeMillis();
                }
                int oldFile = t.addonPieceIsolationFile;
                if (t.addonPieceIsolationReady && oldFile >= 0 && oldFile < fs.numFiles()
                        && oldFile != file) {
                    int oldFirst = fs.pieceIndexAtFile(oldFile);
                    int oldLast = fs.lastPieceIndexAtFile(oldFile);
                    for (int piece = oldFirst; piece <= oldLast; piece++) {
                        h.piecePriority(piece, Priority.IGNORE);
                    }
                }
                // Keep every piece of the selected media file at normal priority so the
                // whole selected file can download in the background. The active playback window
                // below receives TOP_PRIORITY/SIX/FIVE. Other torrent files remain excluded by
                // the file-level priorities applied in applyPriority().
                Priority backgroundPriority = TorrentPieceWindowPolicy.keepSelectedFileTailDownloadable(isolate)
                    ? Priority.DEFAULT : Priority.IGNORE;
                for (int piece = first; piece <= last; piece++) {
                    h.piecePriority(piece, backgroundPriority);
                }
                t.addonPieceIsolationFile = file;
                t.addonPieceIsolationReady = true;
                t.addonPieceIsolationDirty = false;
            }

            // The maintenance worker slides this window every 700 ms. Completed pieces
            // behind the frontier remain on disk. The gradient is deliberately limited
            // to addon-owned ephemeral sessions: keep normal Torrent Player/Downloader
            // behavior unchanged while preventing a flat TOP_PRIORITY tie in Nuvio.
            if (isolate) {
                // Keep one exact frontier piece at 7, the next two at 6, the next three at 5,
                // and the remainder at normal priority as a bounded throughput buffer.
                for (int piece = frontier; piece <= end; piece++) {
                    if (h.havePiece(piece)) continue;
                    int distance = piece - frontier;
                    Priority desired;
                    if (distance == 0) desired = Priority.TOP_PRIORITY;
                    else if (distance <= 2) desired = Priority.SIX;
                    else if (distance <= 5) desired = Priority.FIVE;
                    else desired = Priority.DEFAULT;
                    if (h.piecePriority(piece) != desired) {
                        h.piecePriority(piece, desired);
                    }
                }
            } else {
                // Preserve the previous full-window priority for explicit Torrent Player
                // sessions and non-addon torrents; this fix targets Nuvio's isolated path.
                for (int piece = frontier; piece <= end; piece++) {
                    if (!h.havePiece(piece) && h.piecePriority(piece) != Priority.TOP_PRIORITY) {
                        h.piecePriority(piece, Priority.TOP_PRIORITY);
                    }
                }
            }

            if (isolate) {
                t.addonPieceWindowStart = frontier;
                t.addonPieceWindowEnd = end;
                t.addonPieceWindowPieces = end - frontier + 1;
                t.addonPieceWindowBytes = Math.min(size,
                    (long) t.addonPieceWindowPieces * (long) pieceLength);
                applyAddonPieceDeadlines(t, h, ti, file, first, last, frontier);
            } else {
                clearAddonPieceDeadlines(t, h, ti);
            }
        } catch (Throwable ignored) {
            // A priority update must never take down the torrent engine.
        }
    }

    /**
     * Reads the native libtorrent state for the beginning of the selected media file.
     * This deliberately reports the actual handle values, not the requested window cached
     * on the Task. Availability counts connected peers that advertise each piece; seeders
     * are not represented by libtorrent's pieceAvailability() metric.
     */
    /**
     * Clear only the previous four-piece deadline range. All indices are checked against
     * current metadata before crossing the libtorrent JNI boundary.
     */
    private static void clearAddonPieceDeadlines(DownloadManager.Task t, TorrentHandle h, TorrentInfo ti) {
        if (t == null || h == null || ti == null) return;
        int oldStart = t.addonDeadlineStart;
        int oldEnd = t.addonDeadlineEnd;
        if (oldStart >= 0 && oldEnd >= oldStart) {
            int safeEnd = Math.min(oldEnd, ti.numPieces() - 1);
            for (int piece = Math.max(0, oldStart); piece <= safeEnd; piece++) {
                try { h.resetPieceDeadline(piece); }
                catch (Throwable ex) {
                    t.addonDeadlineLastError = "reset piece " + piece + ": " + ex.getClass().getSimpleName();
                }
            }
        }
        t.addonDeadlineFile = NO_STREAM;
        t.addonDeadlineStart = -1;
        t.addonDeadlineEnd = -1;
        t.addonDeadlineCount = 0;
    }

    /**
     * Schedule only the next four missing pieces as time-critical. Deadlines are relative
     * milliseconds (3, 6, 9 and 12 seconds). The rest of the selected file remains rarest-first.
     * Called only when the frontier changes, so deadlines are not repeatedly pushed out by
     * the 700 ms maintenance loop.
     */
    private static void applyAddonPieceDeadlines(DownloadManager.Task t, TorrentHandle h,
            TorrentInfo ti, int file, int firstPiece, int lastFilePiece, int frontier) {
        if (t == null || h == null || ti == null || t.addonDeadlinesDisabled) return;
        int torrentPieceCount = ti.numPieces();
        if (!h.isValid() || torrentPieceCount <= 0 || firstPiece < 0
                || lastFilePiece < firstPiece || frontier < firstPiece
                || frontier > lastFilePiece || frontier >= torrentPieceCount) return;

        int rangeEnd = TorrentStreamingDeadlinePolicy.deadlineRangeEnd(
            frontier, lastFilePiece, torrentPieceCount);
        if (rangeEnd < frontier) return;
        if (t.addonDeadlineFile == file && t.addonDeadlineStart == frontier
                && t.addonDeadlineEnd == rangeEnd) return;

        clearAddonPieceDeadlines(t, h, ti);
        int applied = 0;
        try {
            int distance = 0;
            for (int piece = frontier; piece <= rangeEnd
                    && distance < TorrentStreamingDeadlinePolicy.MAX_CRITICAL_PIECES; piece++) {
                if (piece < firstPiece || piece > lastFilePiece || piece >= torrentPieceCount) continue;
                if (h.havePiece(piece)) continue;
                int deadlineMs = TorrentStreamingDeadlinePolicy.deadlineMillisForDistance(distance);
                if (deadlineMs < 0) continue;
                h.setPieceDeadline(piece, deadlineMs);
                applied++;
                distance++;
            }
            t.addonDeadlineFile = file;
            t.addonDeadlineStart = frontier;
            t.addonDeadlineEnd = rangeEnd;
            t.addonDeadlineCount = applied;
            t.addonDeadlineApplyCount++;
            t.addonDeadlineLastAt = System.currentTimeMillis();
            t.addonDeadlineLastError = "";
        } catch (Throwable ex) {
            t.addonDeadlinesDisabled = true;
            t.addonDeadlineLastError = ex.getClass().getSimpleName() + ": "
                + (ex.getMessage() == null ? "falha JNI ao definir prazo da peça" : ex.getMessage());
            try { clearAddonPieceDeadlines(t, h, ti); } catch (Throwable ignored) { }
        }
    }

    private static org.json.JSONObject pieceDiagnosticItem(int piece, TorrentHandle h,
            int[] availability, java.util.Map<Integer, PartialPieceInfo> partialByPiece) throws Exception {
        org.json.JSONObject item = new org.json.JSONObject();
        item.put("index", piece);
        item.put("have", h.havePiece(piece));
        item.put("priority", String.valueOf(h.piecePriority(piece)));
        item.put("availabilityPeers", availability != null && piece < availability.length
            ? availability[piece] : -1);
        PartialPieceInfo partial = partialByPiece.get(piece);
        item.put("queued", partial != null);
        item.put("blocksInPiece", partial != null ? partial.blocksInPiece() : 0);
        item.put("blocksFinished", partial != null ? partial.finished() : 0);
        item.put("blocksWriting", partial != null ? partial.writing() : 0);
        item.put("blocksRequested", partial != null ? partial.requested() : 0);
        return item;
    }

    public org.json.JSONObject pieceDiagnostics(DownloadManager.Task t) {
        org.json.JSONObject out = new org.json.JSONObject();
        TorrentHandle h = handle(t);
        if (t == null || h == null || !h.isValid()) {
            try { out.put("error", "torrent handle unavailable"); } catch (Exception ignored) { }
            return out;
        }
        try {
            TorrentInfo ti = h.torrentFile();
            if (ti == null) {
                out.put("error", "torrent metadata unavailable");
                return out;
            }
            FileStorage fs = ti.files();
            int file = t.priorityFile;
            if (file < 0 || file >= fs.numFiles()) {
                out.put("error", "no selected streaming file");
                return out;
            }
            int first = fs.pieceIndexAtFile(file);
            int last = fs.lastPieceIndexAtFile(file);
            if (first < 0 || last < first) {
                out.put("error", "invalid selected-file piece range");
                return out;
            }
            int pieceLength = ti.pieceLength();
            long fileOffset = fs.fileOffset(file);
            long fileSize = fs.fileSize(file);
            long contiguousBytes = Math.min(fileContiguous(t, file), fileSize);
            long playbackReadBytes = TorrentPieceWindowPolicy.frontierBytes(
                t.fromAddon && t.ephemeral, contiguousBytes, t.addonPlaybackReadBytes, fileSize);
            int playbackFrontier = -1;
            if (playbackReadBytes < fileSize && pieceLength > 0) {
                long absoluteRead = fileOffset + playbackReadBytes;
                playbackFrontier = (int) Math.max(first, Math.min((long) last, absoluteRead / pieceLength));
            }
            // The piece that actually blocks the next sequential read is at the verified
            // contiguous boundary, not the piece FFmpeg has already consumed.
            int frontier = -1;
            if (contiguousBytes < fileSize && pieceLength > 0) {
                long absoluteMissing = fileOffset + contiguousBytes;
                frontier = (int) Math.max(first, Math.min((long) last, absoluteMissing / pieceLength));
            }

            int windowStart = t.addonPieceWindowStart >= first
                ? Math.min(last, t.addonPieceWindowStart) : first;
            int[] availability = h.pieceAvailability();
            java.util.HashMap<Integer, PartialPieceInfo> partialByPiece = new java.util.HashMap<>();
            int downloadQueueEntries = 0;
            try {
                java.util.ArrayList<PartialPieceInfo> queue = h.getDownloadQueue();
                downloadQueueEntries = queue.size();
                for (PartialPieceInfo partial : queue) {
                    partialByPiece.put(partial.pieceIndex(), partial);
                }
            } catch (Throwable ignored) { }
            org.json.JSONArray initialSample = new org.json.JSONArray();
            for (int piece = first; piece <= Math.min(last, first + 5); piece++) {
                initialSample.put(pieceDiagnosticItem(piece, h, availability, partialByPiece));
            }
            org.json.JSONArray sample = new org.json.JSONArray();
            if (frontier >= 0) {
                for (int piece = frontier; piece <= Math.min(last, frontier + 5); piece++) {
                    sample.put(pieceDiagnosticItem(piece, h, availability, partialByPiece));
                }
            }
            PartialPieceInfo frontierPartial = frontier >= 0 ? partialByPiece.get(frontier) : null;

            out.put("fileIndex", file);
            out.put("contiguousBytes", contiguousBytes);
            out.put("playbackReadBytes", playbackReadBytes);
            out.put("frontierUsesPlaybackReadPosition", t.fromAddon && t.ephemeral);
            out.put("selectedFileBackgroundDownload",
                TorrentPieceWindowPolicy.keepSelectedFileTailDownloadable(t.fromAddon && t.ephemeral));
            out.put("selectedFileTailPriority",
                t.fromAddon && t.ephemeral ? "DEFAULT" : "file-selection");
            out.put("sequentialDownloadEnabled",
                TorrentPieceWindowPolicy.useSequentialDownload(t.fromAddon && t.ephemeral));
            out.put("piecePickerMode",
                t.fromAddon && t.ephemeral ? "rarest-first + time-critical deadlines" : "legacy sequential");
            out.put("pieceDeadlineStart", t.addonDeadlineStart);
            out.put("pieceDeadlineEnd", t.addonDeadlineEnd);
            out.put("pieceDeadlineCount", t.addonDeadlineCount);
            out.put("pieceDeadlineApplyCount", t.addonDeadlineApplyCount);
            out.put("pieceDeadlineLastAt", t.addonDeadlineLastAt);
            out.put("pieceDeadlinesDisabled", t.addonDeadlinesDisabled);
            out.put("pieceDeadlineLastError", t.addonDeadlineLastError);
            out.put("pieceDeadlineFirstMs", TorrentStreamingDeadlinePolicy.FIRST_DEADLINE_MS);
            out.put("pieceDeadlineStepMs", TorrentStreamingDeadlinePolicy.DEADLINE_STEP_MS);
            out.put("diskQueueLimitMiB", MAX_QUEUED_DISK_MIB);
            out.put("boostedPlaybackWindowBytes",
                t.fromAddon && t.ephemeral ? 64L * MIB : 0L);
            out.put("playbackFrontierPiece", playbackFrontier);
            out.put("frontierPiece", frontier);
            out.put("frontierPieceComplete", frontier < 0);
            out.put("frontierPieceHave", frontier < 0 || h.havePiece(frontier));
            out.put("frontierPiecePriority", frontier >= 0 ? String.valueOf(h.piecePriority(frontier)) : "complete");
            out.put("frontierPieceAvailabilityPeers",
                frontier >= 0 && availability != null && frontier < availability.length
                    ? availability[frontier] : -1);
            out.put("frontierPieceQueued", frontierPartial != null);
            out.put("frontierPieceBlocksInPiece", frontierPartial != null ? frontierPartial.blocksInPiece() : 0);
            out.put("frontierPieceBlocksFinished", frontierPartial != null ? frontierPartial.finished() : 0);
            out.put("frontierPieceBlocksWriting", frontierPartial != null ? frontierPartial.writing() : 0);
            out.put("frontierPieceBlocksRequested", frontierPartial != null ? frontierPartial.requested() : 0);
            out.put("priorityStrategy", t.fromAddon && t.ephemeral
                ? "frontier-gradient-v3-time-critical" : "full-window-top-priority");
            out.put("pieceIsolationResetCount", t.addonPieceIsolationResetCount);
            out.put("pieceIsolationSentinelPiece", t.addonPieceIsolationSentinelPiece);
            out.put("pieceIsolationSentinelPriority", t.addonPieceIsolationSentinelPriority);
            out.put("pieceIsolationLastResetAt", t.addonPieceIsolationLastResetAt);
            PartialPieceInfo firstPartial = partialByPiece.get(first);
            out.put("downloadQueueEntries", downloadQueueEntries);
            out.put("firstPieceQueued", firstPartial != null);
            out.put("firstPieceBlocksInPiece", firstPartial != null ? firstPartial.blocksInPiece() : 0);
            out.put("firstPieceBlocksFinished", firstPartial != null ? firstPartial.finished() : 0);
            out.put("firstPieceBlocksWriting", firstPartial != null ? firstPartial.writing() : 0);
            out.put("firstPieceBlocksRequested", firstPartial != null ? firstPartial.requested() : 0);
            PieceEventHistory pieceHistory = pieceEventHistory.get(t.hash == null ? "" : t.hash);
            out.put("pieceEvents", pieceHistory != null
                ? pieceHistory.snapshot(first, frontier) : new org.json.JSONObject());
            out.put("firstPiece", first);
            out.put("lastPiece", last);
            out.put("firstPieceHave", h.havePiece(first));
            out.put("firstPiecePriority", String.valueOf(h.piecePriority(first)));
            out.put("firstPieceAvailabilityPeers",
                availability != null && first < availability.length ? availability[first] : -1);
            out.put("windowStart", windowStart);
            out.put("windowStartHave", h.havePiece(windowStart));
            out.put("windowStartPriority", String.valueOf(h.piecePriority(windowStart)));
            out.put("windowStartAvailabilityPeers",
                availability != null && windowStart < availability.length
                    ? availability[windowStart] : -1);
            out.put("initialSample", initialSample);
            out.put("sample", sample);
        } catch (Throwable e) {
            try {
                out.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
            } catch (Exception ignored) { }
        }
        return out;
    }

    /** Index of the file to stream for a torrent (biggest video), or NO_STREAM. */
    public int pickBestFile(DownloadManager.Task t) {
        TorrentHandle h = handle(t);
        if (h == null || !h.isValid()) return NO_STREAM;
        TorrentInfo ti = h.torrentFile();
        if (ti == null) return NO_STREAM;
        FileStorage fs = ti.files();
        return pickStreamFile(fs, wantedMask(t, fs.numFiles()));
    }

    static boolean isVideo(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".avi") || n.endsWith(".mov")
            || n.endsWith(".webm") || n.endsWith(".m4v") || n.endsWith(".ts") || n.endsWith(".mpg")
            || n.endsWith(".mpeg") || n.endsWith(".wmv") || n.endsWith(".flv");
    }

    /** Biggest playable video among the wanted files (falls back to the biggest file). */
    private static int pickStreamFile(FileStorage fs, boolean[] want) {
        int best = -1, bestAny = -1;
        long bestSize = -1, bestAnySize = -1;
        for (int i = 0; i < fs.numFiles(); i++) {
            if (want != null && !want[i]) continue;
            long size = fs.fileSize(i);
            if (size > bestAnySize) { bestAnySize = size; bestAny = i; }
            if (size > bestSize && isVideo(fs.fileName(i))) { bestSize = size; best = i; }
        }
        return best >= 0 ? best : bestAny;
    }

    /** Index of a file inside a torrent by its absolute path, or -1. */
    public int indexOfFile(DownloadManager.Task t, String absolutePath) {
        TorrentHandle h = handle(t);
        if (h == null || t.dest == null) return -1;
        TorrentInfo ti = h.torrentFile();
        if (ti == null) return -1;
        FileStorage fs = ti.files();
        String base = new File(t.dest).getAbsolutePath();
        String target = new File(absolutePath).getAbsolutePath();
        for (int i = 0; i < fs.numFiles(); i++) {
            if (new File(base, fs.filePath(i)).getAbsolutePath().equals(target)) return i;
        }
        return -1;
    }

    /** Bytes already downloaded for one file of a torrent (0 when unknown). */
    public long fileDownloaded(DownloadManager.Task t, int fileIndex) {
        TorrentHandle h = handle(t);
        if (h == null || !h.isValid()) return 0;
        TorrentInfo ti = h.torrentFile();
        if (ti == null) return 0;
        long[] progress = fileProgressOf(h, ti.files().numFiles());
        return progress != null && fileIndex >= 0 && fileIndex < progress.length ? progress[fileIndex] : 0;
    }

    /**
     * Contiguous bytes available from the first byte of one file. Unlike fileDownloaded(),
     * this never includes later pieces fetched out of order, so a producer can safely read
     * the file from offset 0 without handing sparse holes to ffmpeg.
     */
    public long fileContiguous(DownloadManager.Task t, int fileIndex) {
        TorrentHandle h = handle(t);
        if (h == null || !h.isValid()) return 0;
        TorrentInfo ti = h.torrentFile();
        if (ti == null) return 0;
        FileStorage fs = ti.files();
        if (fileIndex < 0 || fileIndex >= fs.numFiles()) return 0;
        long fileOffset = fs.fileOffset(fileIndex);
        long fileSize = fs.fileSize(fileIndex);
        if (fileSize <= 0) return 0;
        int firstPiece = fs.pieceIndexAtFile(fileIndex);
        int lastPiece = fs.lastPieceIndexAtFile(fileIndex);
        int pieceLength = ti.pieceLength();
        if (firstPiece < 0 || lastPiece < firstPiece || pieceLength <= 0) return 0;
        long totalSize = ti.totalSize();
        long contiguous = 0;
        for (int p = firstPiece; p <= lastPiece; p++) {
            if (!h.havePiece(p)) break;
            long pieceStart = (long) p * pieceLength;
            long pieceEnd = Math.min(pieceStart + pieceLength, totalSize);
            long from = Math.max(pieceStart, fileOffset);
            long to = Math.min(pieceEnd, fileOffset + fileSize);
            if (to > from) contiguous += to - from;
        }
        return Math.min(contiguous, fileSize);
    }

    private long[] fileProgressOf(TorrentHandle h, int files) {
        try {
            return h.fileProgress(new file_progress_flags_t());
        } catch (Throwable ignored) {
            try {
                return h.fileProgress();
            } catch (Throwable ignored2) {
                return null;
            }
        }
    }

    void pause(DownloadManager.Task t) {
        TorrentHandle h = handle(t);
        if (h != null) pauseHandle(h);
    }

    synchronized void resume(DownloadManager.Task t) throws IOException {
        TorrentHandle h = handle(t);
        if (h == null) throw new IOException("torrent not loaded");
        h.setFlags(TorrentFlags.AUTO_MANAGED);
        h.resume();
        if (t.awaitingSelection && t.selected == null) {
            // Stay metadata-only until the user chooses; resume() above only re-enables the
            // swarm connection so the list can arrive.
            applyPriority(t);
        }
    }

    /** Re-enables a held torrent (metadata only) without downloading payload. */
    synchronized void prepareMetadata(DownloadManager.Task t) {
        TorrentHandle h = handle(t);
        if (h == null || !h.isValid()) return;
        try {
            h.setFlags(TorrentFlags.AUTO_MANAGED);
            h.resume();
            applyPriority(t);
            h.forceDHTAnnounce();
            if (!h.trackers().isEmpty()) h.forceReannounce();
        } catch (Throwable ignored) { }
    }

    void remove(DownloadManager.Task t, boolean deleteFiles) {
        TorrentHandle h = handle(t);
        if (h != null) {
            if (deleteFiles) session.remove(h, SessionHandle.DELETE_FILES);
            else session.remove(h);
        }
        if (t.hash != null) new File(torrentDir, t.hash + ".torrent").delete();
    }

    synchronized void stop() {
        try {
            session.stop();
        } catch (Throwable ignored) { }
    }

    /** Flags used when a magnet is added: metadata is fetched, payload is not. */
    private static torrent_flags_t metadataFlags() {
        return new torrent_flags_t().or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD);
    }

    private void pauseHandle(TorrentHandle h) {
        h.unsetFlags(TorrentFlags.AUTO_MANAGED);
        h.pause();
    }

    private TorrentHandle handle(DownloadManager.Task t) {
        if (t.hash == null) return null;
        try {
            TorrentHandle h = session.find(Sha1Hash.parseHex(t.hash));
            return h != null && h.isValid() ? h : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /** Internal metadata wins; shared cache survives isolated test-app uninstall/reinstall. */
    private File findTorrentMetadata(String hash) {
        File internal = new File(torrentDir, hash + ".torrent");
        if (internal.isFile()) return internal;
        File shared = new File(sharedTorrentDir, hash + ".torrent");
        return shared.isFile() ? shared : internal;
    }

    private void persistTorrentMetadata(String hash, byte[] data) {
        if (hash == null || hash.isEmpty() || data == null || data.length == 0) return;
        try { writeAtomically(new File(torrentDir, hash + ".torrent"), data); }
        catch (Throwable e) {
            Log.w("NexShareTorrent", "internal metadata write failed: " + e.getMessage());
        }
        try {
            if (!sharedTorrentDir.isDirectory() && !sharedTorrentDir.mkdirs()) {
                throw new IOException("shared metadata folder unavailable");
            }
            writeAtomically(new File(sharedTorrentDir, hash + ".torrent"), data);
        } catch (Throwable e) {
            // Continue working with app-private storage if Android has not granted
            // all-files access. The shared copy is a resilience enhancement.
            Log.w("NexShareTorrent", "shared metadata cache unavailable: " + e.getMessage());
        }
    }

    private static void writeAtomically(File target, byte[] data) throws IOException {
        File parent = target.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
            throw new IOException("metadata directory unavailable");
        }
        File temp = new File(parent, target.getName() + ".tmp");
        try (OutputStream out = new FileOutputStream(temp)) {
            out.write(data);
            out.flush();
        }
        if (target.exists() && !target.delete()) {
            temp.delete();
            throw new IOException("cannot replace metadata file");
        }
        if (!temp.renameTo(target)) {
            temp.delete();
            throw new IOException("cannot commit metadata file");
        }
    }

    private static void write(File f, byte[] data) throws IOException {
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
    }

    /** Sentinel: no streaming priority requested. */
    public static final int NO_STREAM = -1;
    /** Sentinel: pick the biggest video file once metadata is available. */
    public static final int AUTO_STREAM = -2;
}
