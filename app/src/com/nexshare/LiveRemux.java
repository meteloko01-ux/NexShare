package com.nexshare;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Real-time container/codec conversion for the web player.
 *
 * <p>ffmpeg reads the torrent file from stdin (fed only with contiguous, already-downloaded
 * bytes) and writes a fragmented MP4 to stdout. Chrome can start playing the first fragment
 * while the rest of the movie is still downloading, so no full-file wait and no VLC jump.</p>
 */
public final class LiveRemux {
    private static final String TAG = "NexShareLive";
    private static volatile String state = "FFmpeg ainda nao foi executado";
    private static volatile String error = "";
    private static volatile int exitCode = -1;
    private static final AtomicLong inputBytes = new AtomicLong();
    private static final AtomicLong outputBytes = new AtomicLong();

    public static String lastState() { return state; }
    public static String lastError() { return error; }
    public static int lastExitCode() { return exitCode; }
    public static long lastInputBytes() { return inputBytes.get(); }
    public static long lastOutputBytes() { return outputBytes.get(); }

    private static synchronized void appendError(String value) {
        if (value == null || value.trim().isEmpty()) return;
        String next = (error.isEmpty() ? "" : error + " | ") + value.trim();
        error = next.length() > 1800 ? next.substring(next.length() - 1800) : next;
    }

    private LiveRemux() { }

    private static volatile Boolean eac3DecoderAvailable;

    /**
     * Checks the bundled FFmpeg decoder list once. Minimal builds may be able to
     * demux and copy E-AC-3 but not decode it for AAC transcoding.
     */
    public static boolean hasEac3Decoder(Context ctx) {
        Boolean cached = eac3DecoderAvailable;
        if (cached != null) return cached.booleanValue();
        synchronized (LiveRemux.class) {
            cached = eac3DecoderAvailable;
            if (cached != null) return cached.booleanValue();
            boolean found = false;
            Process probe = null;
            try {
                File bin = binary(ctx);
                if (bin == null) {
                    eac3DecoderAvailable = Boolean.FALSE;
                    return false;
                }
                probe = new ProcessBuilder(bin.getAbsolutePath(), "-hide_banner", "-decoders")
                    .redirectErrorStream(true).start();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        probe.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String[] fields = line.trim().split("\\s+");
                        if (fields.length >= 2 && fields[0].length() == 6
                                && fields[0].charAt(0) == 'A' && "eac3".equals(fields[1])) {
                            found = true;
                        }
                    }
                }
                int code = probe.waitFor();
                eac3DecoderAvailable = Boolean.valueOf(code == 0 && found);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                eac3DecoderAvailable = Boolean.FALSE;
            } catch (Exception e) {
                Log.w(TAG, "could not inspect FFmpeg E-AC-3 decoder: " + e.getMessage());
                eac3DecoderAvailable = Boolean.FALSE;
            } finally {
                if (probe != null && probe.isAlive()) probe.destroy();
            }
            return eac3DecoderAvailable.booleanValue();
        }
    }

    /** The bundled ffmpeg executable, or null when this ABI has no build. */
    public static File binary(Context ctx) {
        File f = new File(ctx.getApplicationInfo().nativeLibraryDir, "libffmpeg.so");
        if (!f.isFile()) return null;
        try {
            if (!f.canExecute()) f.setExecutable(true, false);
        } catch (SecurityException ignored) { }
        return f.isFile() ? f : null;
    }

    public static boolean available(Context ctx) {
        File b = binary(ctx);
        return b != null && b.canExecute();
    }

    /**
     * Streams a fragmented MP4 to {@code out} until the source ends or the client disconnects.
     * The caller owns HTTP headers and must close {@code out}.
     */
    public static void stream(Context ctx, File source, DownloadManager.StreamRef ref, OutputStream out)
            throws IOException {
        inputBytes.set(0);
        outputBytes.set(0);
        error = "";
        exitCode = -1;
        state = "Iniciando FFmpeg";
        File bin = binary(ctx);
        if (bin == null) {
            state = "FFmpeg nao encontrado para esta arquitetura";
            throw new IOException("ffmpeg is not bundled for this ABI");
        }

        // This APK's minimal FFmpeg may lack the E-AC-3 decoder. If so, pass
        // the original audio bitstream through instead of requesting a decode.
        boolean transcodeAudioToAac = hasEac3Decoder(ctx);
        Log.i(TAG, transcodeAudioToAac
            ? "Audio: AAC transcode (E-AC-3 decoder available)"
            : "Audio: passthrough (FFmpeg has no E-AC-3 decoder)");
        List<String> cmd = new ArrayList<>();
        cmd.add(bin.getAbsolutePath());
        cmd.add("-hide_banner");
        cmd.add("-loglevel"); cmd.add("error");
        cmd.add("-max_alloc"); cmd.add("268435456");
        cmd.add("-fflags"); cmd.add("+genpts");
        cmd.add("-probesize"); cmd.add("5M");
        cmd.add("-analyzeduration"); cmd.add("5M");
        cmd.add("-i"); cmd.add("pipe:0");
        cmd.add("-threads"); cmd.add("1");
        cmd.add("-map"); cmd.add("0:V:0");
        cmd.add("-map"); cmd.add("0:a:0?");
        cmd.add("-sn"); cmd.add("-dn");
        cmd.add("-c:v"); cmd.add("copy");
        cmd.add("-c:a"); cmd.add(transcodeAudioToAac ? "aac" : "copy");
        if (transcodeAudioToAac) {
            cmd.add("-b:a"); cmd.add("192k");
            cmd.add("-ac"); cmd.add("2");
        }
        cmd.add("-movflags"); cmd.add("+frag_keyframe+delay_moov+default_base_moof");
        cmd.add("-max_muxing_queue_size"); cmd.add("4096");
        cmd.add("-flush_packets"); cmd.add("1");
        cmd.add("-f"); cmd.add("mp4");
        cmd.add("pipe:1");

        Process p;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(false);
            p = pb.start();
        } catch (Exception e) {
            throw new IOException("ffmpeg did not start: " + e.getMessage(), e);
        }

        state = "FFmpeg iniciado; aguardando dados contiguos do torrent";
        Thread err = new Thread(() -> drain(p.getErrorStream()), "ffmpeg-stderr");
        err.setDaemon(true);
        err.start();
        Thread feeder = new Thread(() -> feed(p, source, ref), "ffmpeg-stdin");
        feeder.setDaemon(true);
        feeder.start();

        byte[] buf = new byte[64 * 1024];
        try (InputStream in = p.getInputStream()) {
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
                outputBytes.addAndGet(n);
                state = "FFmpeg enviou " + outputBytes.get() + " bytes";
            }
        } catch (IOException e) {
            state = "Conexao do player encerrada: " + e.getMessage();
            Log.d(TAG, "client disconnected: " + e.getMessage());
        } finally {
            try { p.getOutputStream().close(); } catch (IOException ignored) { }
            feeder.interrupt();
            try {
                if (p.waitFor(700, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    exitCode = p.exitValue();
                } else {
                    p.destroy();
                    if (p.waitFor(300, java.util.concurrent.TimeUnit.MILLISECONDS)) exitCode = p.exitValue();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                p.destroy();
            }
            if (outputBytes.get() == 0) {
                state = "FFmpeg terminou sem enviar dados de video";
                if (error.isEmpty() && inputBytes.get() == 0) appendError("Nenhum byte contiguo do arquivo chegou ao FFmpeg");
            } else {
                state = "FFmpeg encerrou; enviado " + outputBytes.get() + " bytes";
            }
        }
    }

    private static void feed(Process p, File source, DownloadManager.StreamRef ref) {
        long size = ref != null ? ref.size() : source.length();
        if (ref != null && size <= 0) ref = null;
        if (size <= 0) size = source.length();
        try (RandomAccessFile raf = new RandomAccessFile(source, "r");
             OutputStream in = p.getOutputStream()) {
            long pos = 0;
            byte[] buf = new byte[64 * 1024];
            while (!Thread.currentThread().isInterrupted() && pos < size) {
                long available = ref != null ? Math.min(ref.contiguous(), size) : size;
                if (available <= pos) {
                    if (ref != null && ref.complete()) {
                        // Refresh past the 300 ms cache before declaring the source finished.
                        available = Math.min(ref.contiguous(true), size);
                        if (available <= pos) break;
                    } else {
                        try { Thread.sleep(120); } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        continue;
                    }
                }
                int want = (int) Math.min(buf.length, available - pos);
                raf.seek(pos);
                int n = raf.read(buf, 0, want);
                if (n <= 0) {
                    try { Thread.sleep(120); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }
                in.write(buf, 0, n);
                in.flush();
                inputBytes.addAndGet(n);
                pos += n;
            }
        } catch (Exception e) {
            appendError("Falha ao alimentar FFmpeg: " + e.getMessage());
            Log.d(TAG, "feeder stopped: " + e.getMessage());
        }
    }

    private static void drain(InputStream in) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.trim().isEmpty()) {
                    appendError(line);
                    Log.w(TAG, line);
                }
            }
        } catch (IOException e) {
            appendError("FFmpeg stderr: " + e.getMessage());
        }
    }
}
