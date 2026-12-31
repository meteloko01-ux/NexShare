package com.nexshare;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** A long-lived "su" process that runs commands one at a time and returns their output. */
public class RootShell {

    private static final RootShell MAIN = new RootShell();
    private static Boolean available;

    private Process proc;
    private OutputStream stdin;
    private InputStream stdout;

    public static RootShell main() {
        return MAIN;
    }

    /** True when this is the root edition and su grants us a uid 0 shell. */
    public static synchronized boolean available() {
        if (!Flavor.ROOT) return false;
        if (available == null) {
            try {
                String[] lines = MAIN.exec("id -u", 15000).trim().split("\\r?\\n");
                available = false;
                for (String line : lines) {
                    if ("0".equals(line.trim())) {
                        available = true;
                        break;
                    }
                }
            } catch (Exception e) {
                available = false;
            }
        }
        return available;
    }

    public static synchronized void resetCheck() {
        available = null;
    }

    private void open() throws IOException {
        if (proc != null) {
            try {
                proc.exitValue();
            } catch (IllegalThreadStateException alive) {
                return;
            }
        }
        // KernelSU (including LKM builds) may not handle a direct ProcessBuilder("su")
        // invocation. Launch through Android's shell using the compatible exec wrapper.
        proc = new ProcessBuilder("/system/bin/sh", "-c", "exec su")
            .redirectErrorStream(true).start();
        stdin = proc.getOutputStream();
        stdout = proc.getInputStream();
    }

    /** Runs a command (stderr merged) and returns its output. */
    public synchronized String exec(String cmd, long timeoutMs) throws IOException {
        return new String(execBytes(cmd, timeoutMs), StandardCharsets.UTF_8);
    }

    public synchronized byte[] execBytes(String cmd, long timeoutMs) throws IOException {
        open();
        String marker = "__NEX_" + UUID.randomUUID().toString().replace("-", "") + "__";
        stdin.write(("(" + cmd + ") 2>&1 </dev/null; echo; echo " + marker + "\n").getBytes(StandardCharsets.UTF_8));
        stdin.flush();
        byte[] m = ("\n" + marker + "\n").getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + timeoutMs;
        byte[] buf = new byte[65536];
        byte[] recent = new byte[m.length];
        int recentCount = 0;
        int recentPos = 0;
        while (true) {
            if (stdout.available() == 0) {
                if (System.currentTimeMillis() > deadline) {
                    kill();
                    throw new IOException("root command timed out");
                }
                try {
                    proc.exitValue();
                    kill();
                    throw new IOException("root shell closed (su denied?)");
                } catch (IllegalThreadStateException alive) {
                    try {
                        Thread.sleep(3);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted");
                    }
                    continue;
                }
            }
            int n = stdout.read(buf, 0, Math.min(buf.length, Math.max(1, stdout.available())));
            if (n < 0) {
                kill();
                throw new IOException("root shell closed");
            }
            out.write(buf, 0, n);
            // Keep only a rolling suffix for marker detection. Avoid converting/copying the
            // entire screenshot-sized output buffer after every 64 KiB read.
            for (int i = 0; i < n; i++) {
                recent[recentPos] = buf[i];
                recentPos = (recentPos + 1) % recent.length;
                if (recentCount < recent.length) recentCount++;
            }
            if (recentCount == m.length && matchesSuffix(recent, recentPos, m)) {
                byte[] all = out.toByteArray();
                byte[] result = new byte[all.length - m.length];
                System.arraycopy(all, 0, result, 0, result.length);
                return result;
            }
        }
    }

    private static boolean matchesSuffix(byte[] ring, int start, byte[] suffix) {
        for (int i = 0; i < suffix.length; i++) {
            if (ring[(start + i) % ring.length] != suffix[i]) return false;
        }
        return true;
    }

    private void kill() {
        if (proc != null) proc.destroy();
        proc = null;
    }

    /** Single-quotes a value for the shell. */
    public static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** Termux's binaries, if the Termux app is installed, so the terminal can use its packages. */
    public static String termuxPrefix() {
        File usr = new File("/data/data/com.termux/files/usr");
        return usr.getPath();
    }
}
