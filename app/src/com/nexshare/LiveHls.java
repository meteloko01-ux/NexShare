package com.nexshare;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Date;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Segmented real-time conversion for addon/torrent playback.
 *
 * FFmpeg starts immediately. Its feeder waits for verified contiguous torrent bytes instead
 * of requiring a completed local file before the player receives a stable HLS URL.
 * Sessions are keyed by torrent/file identity rather than by pathname alone.
 */
public final class LiveHls {
    private static final String TAG = "NexShareHls";
    private static final long IDLE_MS = 5 * 60_000L;
    private static final long SOURCE_WAIT_MS = 120_000L;
    /** Limit how much addon HLS video FFmpeg can generate beyond what the TV consumed. */
    public static final long DEFAULT_ADDON_AHEAD_LIMIT_BYTES = 128L * 1024L * 1024L;
    private static final int TARGET_DURATION = HlsPlaylistDurationPolicy.TARGET_DURATION_SECONDS;
    private static final Map<String, Session> SESSIONS = new ConcurrentHashMap<>();
    private static final AtomicInteger STARTING = new AtomicInteger();
    private static File root;
    private static Thread cleaner;
    private static final Object DIAG_LOCK = new Object();
    private static volatile long cachedAddonAheadBytes;
    private static volatile long cachedAddonAheadComputedAt;

    private LiveHls() { }

    public static final class Session {
        public final String id;
        public final String key;
        public final File dir;
        public final File playlist;
        public final Process process;
        public final File source;
        public final DownloadManager.StreamRef ref;
        /** Current disk-backed HLS lead limit; it can change while the session is playing. */
        public volatile long aheadLimitBytes;
        /** True when short segments are cut between keyframes for long-GOP sources. */
        public final boolean splitByTime;
        public volatile long lastAccess = System.currentTimeMillis();
        public volatile boolean closed;
        public volatile Thread feeder;
        public volatile int exitCode = -1;
        public volatile boolean processExited;
        public volatile String state = "FFmpeg iniciado; aguardando dados do torrent";
        private final AtomicLong inputBytes = new AtomicLong();
        private final AtomicLong httpBytes = new AtomicLong();
        // Segment files are deleted as the live playlist slides. Keep monotonic lifetime totals
        // so the output-ahead limiter does not mistake deleted old segments for consumed media.
        private final Set<String> accountedSegments = java.util.Collections.newSetFromMap(
            new ConcurrentHashMap<String, Boolean>());
        private final AtomicLong generatedBytesTotal = new AtomicLong();
        private final AtomicInteger generatedSegmentsTotal = new AtomicInteger();
        private final java.util.concurrent.atomic.AtomicInteger highestGeneratedSegment = new java.util.concurrent.atomic.AtomicInteger(-1);
        private final java.util.concurrent.atomic.AtomicInteger lastRequestedSegment = new java.util.concurrent.atomic.AtomicInteger(-1);
        private final java.util.concurrent.atomic.AtomicInteger lastSuccessfullyServedSegment = new java.util.concurrent.atomic.AtomicInteger(-1);
        private volatile int currentSegmentLag;
        private volatile boolean waitingForClientSegments;
        private volatile int segmentBackpressurePauseCount;
        private volatile long segmentBackpressureLastPauseAt;
        private final StringBuilder tail = new StringBuilder();
        private final AtomicInteger playlistRequests = new AtomicInteger();
        private final AtomicInteger segmentRequests = new AtomicInteger();
        private final AtomicLong lastPlaylistAt = new AtomicLong();
        private final AtomicLong lastSegmentAt = new AtomicLong();
        private final AtomicLong lastSegmentResponseAt = new AtomicLong();
        private final AtomicLong lastSegmentBytes = new AtomicLong();
        private volatile int lastPlaylistFirstSegment = -1;
        private volatile int lastPlaylistLastSegment = -1;
        private volatile int lastPlaylistSegmentCount;
        private volatile String lastSegmentName = "";
        private volatile int lastSegmentStatus;

        Session(String id, String key, File dir, File source, Process process,
                DownloadManager.StreamRef ref, long aheadLimitBytes, boolean splitByTime) {
            this.id = id;
            this.key = key;
            this.dir = dir;
            this.source = source;
            this.playlist = new File(dir, "index.m3u8");
            this.process = process;
            this.ref = ref;
            this.aheadLimitBytes = Math.max(64L * 1024L * 1024L, aheadLimitBytes);
            this.splitByTime = splitByTime;
        }

        public void touch() { lastAccess = System.currentTimeMillis(); }
        public File segment(String name) { return new File(dir, name); }

        public void notePlaylistRequest() {
            playlistRequests.incrementAndGet();
            lastPlaylistAt.set(System.currentTimeMillis());
        }

        public void notePlaylistManifest(String text) {
            int first = Integer.MAX_VALUE;
            int last = -1;
            int count = 0;
            if (text != null) {
                int pos = 0;
                while ((pos = text.indexOf("seg", pos)) >= 0) {
                    int start = pos + 3;
                    int end = start + 6;
                    if (end + 3 <= text.length()
                            && text.charAt(end) == '.'
                            && text.charAt(end + 1) == 't'
                            && text.charAt(end + 2) == 's') {
                        int value = 0;
                        boolean valid = true;
                        for (int i = start; i < end; i++) {
                            char c = text.charAt(i);
                            if (c < '0' || c > '9') { valid = false; break; }
                            value = value * 10 + (c - '0');
                        }
                        if (valid) {
                            first = Math.min(first, value);
                            last = Math.max(last, value);
                            count++;
                        }
                    }
                    pos = start;
                }
            }
            lastPlaylistFirstSegment = count == 0 ? -1 : first;
            lastPlaylistLastSegment = count == 0 ? -1 : last;
            lastPlaylistSegmentCount = count;
        }

        private static int parseSegmentNumber(String name) {
            if (name == null || !name.startsWith("seg") || !name.endsWith(".ts")) return -1;
            int end = name.length() - 3;
            if (end <= 3) return -1;
            int value = 0;
            for (int i = 3; i < end; i++) {
                char c = name.charAt(i);
                if (c < '0' || c > '9') return -1;
                value = value * 10 + (c - '0');
            }
            return value;
        }

        private static void updateMaximum(java.util.concurrent.atomic.AtomicInteger target, int value) {
            if (value < 0) return;
            int previous;
            do {
                previous = target.get();
                if (value <= previous) return;
            } while (!target.compareAndSet(previous, value));
        }

        public void noteSegmentRequest(String name) {
            int number = parseSegmentNumber(name);
            if (number >= 0) lastRequestedSegment.set(number);
            segmentRequests.incrementAndGet();
            lastSegmentAt.set(System.currentTimeMillis());
            lastSegmentName = name == null ? "" : name;
            lastSegmentStatus = 0;
            lastSegmentBytes.set(0L);
        }

        public void noteSegmentResponse(String name, int status, long bytes) {
            noteSegmentResponse(name, status, bytes, -1L);
        }

        public void noteSegmentResponse(String name, int status, long bytes, long expectedSegmentBytes) {
            lastSegmentResponseAt.set(System.currentTimeMillis());
            lastSegmentName = name == null ? "" : name;
            lastSegmentStatus = status;
            lastSegmentBytes.set(Math.max(0L, bytes));
            if (HlsBackpressurePolicy.isFullSegmentResponse(status, bytes, expectedSegmentBytes)) {
                updateMaximum(lastSuccessfullyServedSegment, parseSegmentNumber(name));
            }
        }

        public int playlistRequests() { return playlistRequests.get(); }
        public int segmentRequests() { return segmentRequests.get(); }
        public long lastPlaylistAt() { return lastPlaylistAt.get(); }
        public long lastSegmentAt() { return lastSegmentAt.get(); }
        public long lastSegmentResponseAt() { return lastSegmentResponseAt.get(); }
        public long lastSegmentBytes() { return lastSegmentBytes.get(); }
        public int lastPlaylistFirstSegment() { return lastPlaylistFirstSegment; }
        public int lastPlaylistLastSegment() { return lastPlaylistLastSegment; }
        public int lastPlaylistSegmentCount() { return lastPlaylistSegmentCount; }
        public String lastSegmentName() { return lastSegmentName; }
        public int lastSegmentStatus() { return lastSegmentStatus; }
        public int highestGeneratedSegmentNumber() {
            accountGeneratedSegments();
            return highestGeneratedSegment.get();
        }
        public int lastRequestedSegmentNumber() { return lastRequestedSegment.get(); }
        public int lastSuccessfullyServedSegmentNumber() { return lastSuccessfullyServedSegment.get(); }
        public int segmentLag() {
            accountGeneratedSegments();
            int lag = HlsBackpressurePolicy.segmentLag(highestGeneratedSegment.get(),
                lastSuccessfullyServedSegment.get(), lastPlaylistFirstSegment);
            currentSegmentLag = lag;
            return lag;
        }
        public int segmentLagLimit() { return HlsBackpressurePolicy.MAX_SEGMENTS_AHEAD; }
        public boolean waitingForClientSegments() { return waitingForClientSegments; }
        public int segmentBackpressurePauseCount() { return segmentBackpressurePauseCount; }
        public long segmentBackpressureLastPauseAt() { return segmentBackpressureLastPauseAt; }

        /** Update the hysteretic segment-based backpressure state. Called by the FFmpeg feeder. */
        public boolean updateClientBackpressure() {
            int lag = segmentLag();
            if (!waitingForClientSegments && HlsBackpressurePolicy.shouldPause(lag)) {
                waitingForClientSegments = true;
                segmentBackpressurePauseCount++;
                segmentBackpressureLastPauseAt = System.currentTimeMillis();
            } else if (waitingForClientSegments && HlsBackpressurePolicy.shouldResume(lag)) {
                waitingForClientSegments = false;
            }
            return waitingForClientSegments;
        }

        public long inputBytes() { return inputBytes.get(); }
        public long httpBytesSent() { return httpBytes.get(); }
        void addInputBytes(long n) { if (n > 0) inputBytes.addAndGet(n); }
        public void addHttpBytes(long n) { if (n > 0) httpBytes.addAndGet(n); }
        public boolean processAlive() {
            try { return !closed && process.isAlive(); }
            catch (Throwable ignored) { return false; }
        }
        private void accountGeneratedSegments() {
            File[] files = dir.listFiles();
            if (files == null) return;
            for (File file : files) {
                String name = file.getName();
                // FFmpeg writes *.ts.tmp and atomically renames it to *.ts on completion.
                if (!file.isFile() || !name.endsWith(".ts")) continue;
                updateMaximum(highestGeneratedSegment, parseSegmentNumber(name));
                if (!accountedSegments.add(name)) continue;
                long len = file.length();
                if (len > 0) {
                    generatedBytesTotal.addAndGet(len);
                    generatedSegmentsTotal.incrementAndGet();
                }
            }
        }
        public long generatedBytes() {
            accountGeneratedSegments();
            return generatedBytesTotal.get();
        }

        /** Generated media that the TV has not consumed yet (retries are counted as sent). */
        public long aheadBytes() {
            return Math.max(0L, generatedBytes() - httpBytesSent());
        }
        public int generatedSegments() {
            accountGeneratedSegments();
            return generatedSegmentsTotal.get();
        }
        public String errorTail() {
            synchronized (tail) { return tail.toString(); }
        }
        void appendError(String line) {
            synchronized (tail) {
                tail.append(line).append('\n');
                if (tail.length() > 4000) tail.delete(0, tail.length() - 4000);
            }
        }
    }

    private static synchronized void init(Context ctx) {
        if (root == null) {
            root = new File(ctx.getCacheDir(), "hls");
            root.mkdirs();
            // HLS sessions are process-local and are never restored. Any directories
            // present when a new process starts are crash leftovers, not live sessions.
            File[] abandoned = root.listFiles();
            if (abandoned != null) for (File stale : abandoned) deleteTree(stale);
        }
        if (cleaner != null && cleaner.isAlive()) return;
        cleaner = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(20_000L);
                    long now = System.currentTimeMillis();
                    for (Session session : new ArrayList<>(SESSIONS.values())) {
                        if (session.closed) {
                            stop(session.id);
                        } else if (session.ref != null && session.ref.isAddonEphemeral()) {
                            // Respect the user-configured addon cleanup policy. Disabling it
                            // keeps an idle addon torrent until manual cleanup or app shutdown.
                            long addonIdleMs = Settings.addonCleanupIdleSeconds(ctx) * 1000L;
                            if (Settings.addonAutoCleanupEnabled(ctx)
                                    && addonIdleMs > 0 && now - session.lastAccess > addonIdleMs) {
                                stop(session.id);
                            }
                        } else if (now - session.lastAccess > IDLE_MS) {
                            stop(session.id);
                        }
                    }
                    File[] old = root == null ? null : root.listFiles();
                    if (old != null) for (File dir : old) {
                        if (now - dir.lastModified() > 24L * 3600_000L) deleteTree(dir);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Throwable e) {
                    Log.w(TAG, "cleanup: " + e.getMessage());
                }
            }
        }, "nexshare-hls-cleaner");
        cleaner.setDaemon(true);
        cleaner.start();
    }

    /** Legacy synchronous API for the regular player. A timeout never destroys the session. */
    public static Session start(Context ctx, File source, DownloadManager.StreamRef ref) throws IOException {
        Session session = startAsync(ctx, source, ref);
        if (!awaitPlaylist(session, 20_000L)) {
            String detail = session.errorTail();
            throw new IOException(session.processAlive()
                ? "HLS aguardando os primeiros dados contíguos do torrent"
                : "FFmpeg encerrou antes do primeiro segmento"
                    + (detail.isEmpty() ? "" : ": " + detail));
        }
        return session;
    }

    /** Starts FFmpeg and returns immediately; regular-player HLS keeps the legacy split mode. */
    public static Session startAsync(Context ctx, File source, DownloadManager.StreamRef ref) throws IOException {
        return startAsyncMode(ctx, source, ref, true);
    }

    /**
     * Addon-only HLS profile. The first attempt aligns TS segment starts to keyframes;
     * WebApi can retry with splitByTime=true if a long GOP delays the first segment.
     */
    public static Session startAddonAsync(Context ctx, File source,
                                           DownloadManager.StreamRef ref,
                                           boolean splitByTime) throws IOException {
        return startAsyncMode(ctx, source, ref, splitByTime);
    }

    /** Stops only the HLS worker, preserving the temporary torrent for an HLS-mode retry. */
    public static void stopForRetry(String id) { stop(id, false); }

    private static Session startAsyncMode(Context ctx, File source,
                                          DownloadManager.StreamRef ref,
                                          boolean splitByTime) throws IOException {
        STARTING.incrementAndGet();
        try {
            init(ctx);
            if (source == null) throw new IOException("arquivo de origem ausente");
            String refKey = ref == null ? "static-file" : ref.identityKey();
            String key = source.getAbsolutePath() + "|" + refKey;
            synchronized (LiveHls.class) {
                for (Session existing : SESSIONS.values()) {
                    if (!key.equals(existing.key)) continue;
                    boolean nativeAlive;
                    try { nativeAlive = existing.process.isAlive(); }
                    catch (Throwable ignored) { nativeAlive = false; }
                    if (nativeAlive && existing.closed) {
                        throw new IOException("A sessão HLS anterior ainda está encerrando");
                    }
                    if (nativeAlive) {
                        existing.touch();
                        return existing;
                    }
                }

                diag("start " + key + " size=" + (ref == null ? source.length() : ref.size()));
                String id = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                File dir = new File(root, id);
                if (!dir.mkdirs()) throw new IOException("sem espaço para o cache HLS");
                boolean transcodeAudioToAac = LiveRemux.hasEac3Decoder(ctx);
                List<String> cmd = new ArrayList<>();
                cmd.add(LiveRemux.binary(ctx).getAbsolutePath());
                cmd.add("-hide_banner");
                cmd.add("-loglevel"); cmd.add("error");
                cmd.add("-max_alloc"); cmd.add("268435456");
                cmd.add("-y");
                cmd.add("-fflags"); cmd.add("+genpts");
                // A 5 MB probe delayed startup on torrents that arrive in small pieces.
                cmd.add("-probesize"); cmd.add("2M");
                cmd.add("-analyzeduration"); cmd.add("2M");
                cmd.add("-i"); cmd.add("pipe:0");
                cmd.add("-threads"); cmd.add("1");
                cmd.add("-map"); cmd.add("0:V:0");
                cmd.add("-map"); cmd.add("0:a:0?");
                cmd.add("-sn");
                cmd.add("-dn");
                cmd.add("-c:v"); cmd.add("copy");
                cmd.add("-c:a"); cmd.add(transcodeAudioToAac ? "aac" : "copy");
                if (transcodeAudioToAac) {
                    cmd.add("-b:a"); cmd.add("192k");
                    cmd.add("-ac"); cmd.add("2");
                }
                cmd.add("-max_muxing_queue_size"); cmd.add("4096");
                // Zero disables the interleave bound and can stall first HLS output on dual-audio MKV.
                // Keep FFmpeg's bounded default so a sparse secondary stream cannot hold the muxer forever.
                cmd.add("-flush_packets"); cmd.add("1");
                // Use a sliding LIVE playlist instead of an unbounded EVENT playlist. The LG
                // GStreamer client consumed the original long EVENT manifest but did not reliably
                // advance to segments appended later, leaving playback stuck at the manifest tail.
                // Keep a two-minute rolling manifest. The earlier 45-segment window left
                // older webOS/GStreamer clients with too little room to recover after delayed
                // playlist reloads. Segment files remain bounded by the live list + delete threshold.
                cmd.add("-hls_time"); cmd.add("1");
                cmd.add("-hls_list_size"); cmd.add("120");
                cmd.add("-hls_delete_threshold"); cmd.add("45");
                cmd.add("-hls_flags");
                cmd.add(splitByTime
                    ? "delete_segments+temp_file+split_by_time"
                    : "delete_segments+temp_file");
                // Do not emit EXT-X-ALLOW-CACHE: webOS TV's native player does not support it.
                cmd.add("-hls_segment_filename");
                cmd.add(new File(dir, "seg%06d.ts").getAbsolutePath());
                cmd.add("-f"); cmd.add("hls");
                cmd.add(new File(dir, "index.m3u8").getAbsolutePath());

                Process process;
                try {
                    process = new ProcessBuilder(cmd).redirectErrorStream(false).start();
                } catch (Exception e) {
                    deleteTree(dir);
                    throw new IOException("ffmpeg não iniciou: " + e.getMessage(), e);
                }

                long aheadLimitBytes = Settings.addonHlsAheadLimitMiB(ctx) * 1024L * 1024L;
                Session session = new Session(id, key, dir, source, process, ref,
                    aheadLimitBytes, splitByTime);
                SESSIONS.put(id, session);
                Thread err = new Thread(() -> drain(session, process.getErrorStream()),
                    "nexshare-hls-err");
                err.setDaemon(true);
                err.start();
                Thread junk = new Thread(() -> drainQuiet(process.getInputStream()),
                    "nexshare-hls-out");
                junk.setDaemon(true);
                junk.start();
                Thread feeder = new Thread(() -> feed(session, ctx), "nexshare-hls-in");
                feeder.setDaemon(true);
                session.feeder = feeder;
                feeder.start();
                Thread watcher = new Thread(() -> {
                    int code = -1;
                    try { code = process.waitFor(); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    session.exitCode = code;
                    session.processExited = true;
                    if (!session.closed) {
                        session.state = code == 0
                            ? "FFmpeg terminou; " + session.generatedSegments() + " segmentos gerados"
                            : "FFmpeg encerrou com código " + code;
                        diag("ffmpeg exit " + code + (session.errorTail().isEmpty()
                            ? "" : ": " + session.errorTail()));
                    }
                }, "nexshare-hls-wait");
                watcher.setDaemon(true);
                watcher.start();
                return session;
            }
        } finally {
            STARTING.decrementAndGet();
        }
    }

    /** Waits for a first complete segment but never cancels a session on timeout. */
    public static boolean awaitPlaylist(Session session, long timeoutMs) {
        if (session == null) return false;
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        do {
            if (playlistReady(session.dir)) return true;
            if (!session.processAlive()) return playlistReady(session.dir);
            try { Thread.sleep(100L); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        } while (System.currentTimeMillis() < deadline);
        return playlistReady(session.dir);
    }

    public static boolean playlistReady(File dir) {
        if (dir == null) return false;
        File playlist = new File(dir, "index.m3u8");
        if (!playlist.isFile()) return false;
        try (RandomAccessFile raf = new RandomAccessFile(playlist, "r")) {
            int len = (int) Math.min(raf.length(), 1 << 20);
            if (len <= 0) return false;
            byte[] data = new byte[len];
            raf.readFully(data);
            String value = new String(data, StandardCharsets.UTF_8);
            return value.contains("#EXTINF") && value.contains("#EXTM3U");
        } catch (IOException e) {
            return false;
        }
    }

    /** Returns the live playlist with a stable target duration, or null before output exists. */
    public static int targetDurationSeconds() { return TARGET_DURATION; }

    /** Maximum actual EXTINF duration currently present in the generated playlist. */
    public static double maxPlaylistSegmentDurationSeconds(Session session) {
        if (session == null || session.playlist == null || !session.playlist.isFile()) return 0.0;
        try (FileInputStream in = new FileInputStream(session.playlist)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                if (out.size() + n > (1 << 20)) break;
                out.write(buffer, 0, n);
            }
            return HlsPlaylistDurationPolicy.maxSegmentDurationSeconds(
                new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return 0.0;
        }
    }

    public static String playlistText(Session session) {
        if (session == null || !playlistReady(session.dir)) return null;
        try (FileInputStream in = new FileInputStream(session.playlist)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                if (out.size() + n > (1 << 20)) break;
                out.write(buffer, 0, n);
            }
            return normalizeTargetDuration(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return null;
        }
    }

    /** Valid live EVENT playlist while FFmpeg is probing or waiting for contiguous pieces. */
    public static String waitingPlaylist() {
        return "#EXTM3U\n"
            + "#EXT-X-VERSION:3\n"
            + "#EXT-X-TARGETDURATION:" + TARGET_DURATION + "\n"
            + "#EXT-X-MEDIA-SEQUENCE:0\n";
    }

    private static String normalizeTargetDuration(String source) {
        String[] lines = source.split("\\n", -1);
        StringBuilder out = new StringBuilder(source.length() + 32);
        boolean found = false;
        for (String line : lines) {
            if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                out.append("#EXT-X-TARGETDURATION:").append(TARGET_DURATION);
                found = true;
            } else {
                out.append(line);
            }
            out.append('\n');
        }
        if (!found) {
            int first = out.indexOf("\n");
            if (first >= 0) out.insert(first + 1,
                "#EXT-X-TARGETDURATION:" + TARGET_DURATION + "\n");
        }
        return out.toString();
    }

    public static Session get(String id) {
        return id == null ? null : SESSIONS.get(id);
    }

    public static int activeSessions() {
        int total = 0;
        for (Session session : SESSIONS.values()) if (session.processAlive()) total++;
        return total;
    }

    /** Apply a newly saved HLS limit to already-running addon sessions without restarting FFmpeg. */
    public static int refreshAddonAheadLimits(Context ctx) {
        long limit = Settings.addonHlsAheadLimitBytes(ctx);
        int updated = 0;
        for (Session session : SESSIONS.values()) {
            if (session.ref == null || !session.ref.isAddonEphemeral() || !session.processAlive()) continue;
            session.aheadLimitBytes = Math.max(64L * 1024L * 1024L, limit);
            updated++;
        }
        return updated;
    }

    /** One shared disk budget prevents multiple simultaneous addon streams multiplying the limit. */
    private static long totalAddonAheadBytes() {
        long now = System.currentTimeMillis();
        if (now - cachedAddonAheadComputedAt < 500L) return cachedAddonAheadBytes;
        synchronized (LiveHls.class) {
            now = System.currentTimeMillis();
            if (now - cachedAddonAheadComputedAt < 500L) return cachedAddonAheadBytes;
            long total = 0L;
            for (Session session : SESSIONS.values()) {
                if (session.ref == null || !session.ref.isAddonEphemeral() || !session.processAlive()) continue;
                long ahead = session.aheadBytes();
                if (ahead > 0L && total <= Long.MAX_VALUE - ahead) total += ahead;
            }
            cachedAddonAheadBytes = total;
            cachedAddonAheadComputedAt = now;
            return total;
        }
    }

    public static boolean hasActiveSessions() {
        return STARTING.get() > 0 || activeSessions() > 0;
    }

    public static void stop(String id) { stop(id, true); }

    /** Stops HLS but keeps the torrent payload so the storage manager can delete selected files only. */
    public static void stopForTaskPreserveTorrent(String taskId) {
        if (taskId == null) return;
        for (Session session : new ArrayList<>(SESSIONS.values())) {
            if (session.ref != null && taskId.equals(session.ref.taskId())) stop(session.id, false);
        }
    }

    public static boolean hasActiveSessionForTask(String taskId) {
        if (taskId == null) return false;
        for (Session session : SESSIONS.values()) {
            if (session.ref != null && taskId.equals(session.ref.taskId()) && session.processAlive()) return true;
        }
        return false;
    }

    public static boolean isSessionDirectoryActive(File dir) {
        if (dir == null) return false;
        String path = dir.getAbsolutePath();
        long now = System.currentTimeMillis();
        for (Session session : SESSIONS.values()) {
            if (!path.equals(session.dir.getAbsolutePath())) continue;
            if (session.processAlive() || now - session.lastAccess < 15_000L) return true;
        }
        return false;
    }

    private static void stop(String id, boolean releaseTorrent) {
        Session session = id == null ? null : SESSIONS.remove(id);
        if (session == null) return;
        session.closed = true;
        session.state = "Sessão HLS encerrada";

        Thread feeder = session.feeder;
        if (feeder != null) feeder.interrupt();
        try { session.process.destroy(); } catch (Throwable ignored) { }

        boolean stopped = false;
        try {
            stopped = session.process.waitFor(1500L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) { }
        if (!stopped) {
            // Reflection keeps compatibility with older Android Process implementations.
            try { Process.class.getMethod("destroyForcibly").invoke(session.process); }
            catch (Throwable ignored) { }
            try {
                stopped = session.process.waitFor(1500L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) { }
        }
        if (feeder != null) {
            try { feeder.join(1000L); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }

        boolean alive;
        try { alive = session.process.isAlive(); }
        catch (Throwable ignored) { alive = !stopped; }
        if (stopped || !alive) {
            deleteTree(session.dir);
            if (releaseTorrent && session.ref != null && !hasSessionForTask(session.ref.taskId())) {
                session.ref.releaseIfEphemeral();
            }
        } else {
            Log.w(TAG, "FFmpeg ainda ativo após encerramento; cache preservado para evitar corrida de escrita");
            // Keep a retry handle. The maintenance worker will try again before releasing
            // the torrent or deleting the directory.
            SESSIONS.put(session.id, session);
        }
    }

    public static boolean hasSessionForTask(String taskId) {
        if (taskId == null) return false;
        for (Session other : SESSIONS.values()) {
            if (other.ref != null && taskId.equals(other.ref.taskId())) return true;
        }
        return false;
    }

    /** Stops every HLS session backed by one temporary addon torrent. */
    public static void stopForTask(String taskId) {
        if (taskId == null) return;
        for (Session session : new ArrayList<>(SESSIONS.values())) {
            if (session.ref != null && taskId.equals(session.ref.taskId())) stop(session.id);
        }
    }

    public static void stopAll() {
        for (String id : new ArrayList<>(SESSIONS.keySet())) stop(id);
    }

    private static void feed(Session session, Context ctx) {
        Process process = session.process;
        File source = session.source;
        DownloadManager.StreamRef ref = session.ref;
        long size = ref != null ? ref.size() : (source.isFile() ? source.length() : 0);
        long waitDeadline = System.currentTimeMillis() + SOURCE_WAIT_MS;
        while (!Thread.currentThread().isInterrupted() && !session.closed
                && process.isAlive() && !source.isFile()
                && System.currentTimeMillis() < waitDeadline) {
            session.state = "FFmpeg aguardando arquivo ser criado pelo torrent";
            try { Thread.sleep(150L); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
        if (!source.isFile()) {
            session.state = "Arquivo do torrent não apareceu no armazenamento";
            session.appendError(session.state);
            try { process.getOutputStream().close(); } catch (IOException ignored) { }
            return;
        }
        if (size <= 0) size = source.length();

        try (RandomAccessFile raf = new RandomAccessFile(source, "r");
             OutputStream input = process.getOutputStream()) {
            long pos = 0;
            if (ref != null && ref.isAddonEphemeral()) ref.resetPlaybackReadBytes();
            long aheadCached = 0;
            long nextAheadCheck = 0;
            boolean waitingForClientSegments = false;
            byte[] buffer = new byte[64 * 1024];
            while (!Thread.currentThread().isInterrupted() && !session.closed
                    && process.isAlive() && pos < size) {
                // A torrent may download at 9 MB/s while the TV consumes HLS much more slowly.
                // Hold FFmpeg at a bounded live window rather than filling the phone with the
                // entire movie before the player has requested those segments.
                if (ref != null && ref.isAddonEphemeral()) {
                    long now = System.currentTimeMillis();
                    if (now >= nextAheadCheck) {
                        // Re-read the effective limit while playing: changing the setting applies
                        // to this session, and automatic mode can shrink/grow with free disk space.
                        session.aheadLimitBytes = Math.max(64L * 1024L * 1024L,
                            Settings.addonHlsAheadLimitBytes(ctx));
                        aheadCached = totalAddonAheadBytes();
                        waitingForClientSegments = session.updateClientBackpressure();
                        nextAheadCheck = now + 500L;
                    }
                    if (waitingForClientSegments) {
                        int lag = session.segmentLag();
                        session.state = "FFmpeg aguardando a TV consumir segmentos ("
                            + lag + "/" + HlsBackpressurePolicy.MAX_SEGMENTS_AHEAD
                            + " segmentos à frente; janela preservada)";
                        try { Thread.sleep(120L); }
                        catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        nextAheadCheck = 0;
                        continue;
                    }
                    if (aheadCached >= session.aheadLimitBytes) {
                        session.state = "FFmpeg aguardando a TV consumir HLS (buffer total "
                            + aheadCached + "/" + session.aheadLimitBytes + " bytes)";
                        try { Thread.sleep(120L); }
                        catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        nextAheadCheck = 0;
                        continue;
                    }
                }
                long available = ref != null
                    ? Math.min(ref.contiguous(), size)
                    : Math.min(source.length(), size);
                if (available <= pos) {
                    if (ref != null && ref.complete()) {
                        available = Math.min(ref.contiguous(true), size);
                        if (available <= pos) break;
                    } else {
                        session.state = "FFmpeg aguardando peças contíguas ("
                            + (ref == null ? 0 : ref.contiguous()) + "/" + size + " bytes)";
                        try { Thread.sleep(120L); }
                        catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        continue;
                    }
                }
                int wanted = (int) Math.min(buffer.length, available - pos);
                raf.seek(pos);
                int read = raf.read(buffer, 0, wanted);
                if (read <= 0) {
                    try { Thread.sleep(100L); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }
                input.write(buffer, 0, read);
                input.flush();
                session.addInputBytes(read);
                pos += read;
                if (ref != null && ref.isAddonEphemeral()) ref.setPlaybackReadBytes(pos);
                session.state = "FFmpeg recebeu " + session.inputBytes() + " bytes contíguos";
            }
        } catch (Exception e) {
            if (!session.closed) {
                session.appendError("Falha ao alimentar FFmpeg: " + e.getMessage());
                session.state = "Falha no alimentador: " + e.getMessage();
                Log.d(TAG, "feeder stopped: " + e.getMessage());
            }
        }
    }

    private static void drain(Session session, InputStream in) {
        byte[] buffer = new byte[4096];
        try (InputStream stream = in) {
            int n;
            while ((n = stream.read(buffer)) > 0) {
                String line = new String(buffer, 0, n, StandardCharsets.UTF_8).trim();
                if (line.isEmpty()) continue;
                Log.w(TAG, line);
                session.appendError(line);
                diag("ffmpeg: " + line);
            }
        } catch (IOException ignored) { }
    }

    private static void drainQuiet(InputStream in) {
        byte[] buffer = new byte[4096];
        try (InputStream stream = in) {
            while (stream.read(buffer) > 0) { }
        } catch (IOException ignored) { }
    }

    private static void diag(String line) {
        if (root == null) return;
        File file = new File(root.getParentFile(), "player.log");
        synchronized (DIAG_LOCK) {
            try {
                if (file.length() > 512 * 1024) file.delete();
                try (FileWriter writer = new FileWriter(file, true)) {
                    writer.write(new Date().toString());
                    writer.write(' ');
                    writer.write(line);
                    writer.write('\n');
                }
            } catch (Throwable ignored) { }
        }
    }

    private static void deleteTree(File file) {
        if (file == null) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
