package com.nexshare;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.ThumbnailUtils;
import android.net.TrafficStats;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Routes for the web UI: static assets, auth, file operations and system stats. */
public class WebApi implements HttpServer.Handler {

    private final Context ctx;
    private final HttpServer[] serverRef;
    private final RootApi rootApi;
    private final WebDavHandler webDavHandler;
    private final Set<String> tokens = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final SharedPreferences sessionPrefs;
    private final Map<String, int[]> failures = new ConcurrentHashMap<>(); // ip -> {count, lockUntilSec}
    private final Map<String, byte[]> assetCache = new ConcurrentHashMap<>();
    private final java.util.Map<String, String> hashes = new java.util.HashMap<>();
    private final LruCache<String, byte[]> thumbs = new LruCache<String, byte[]>(16 * 1024 * 1024) {
        @Override
        protected int sizeOf(String k, byte[] v) {
            return v.length;
        }
    };
    // Public fallback trackers are used only when the configured CineBiel stream
    // contains no tracker sources. This prevents a hash-only magnet from depending on DHT
    // bootstrap alone for its first metadata exchange.
    private static final String[] DEFAULT_ADDON_TRACKERS = new String[] {
        "udp://open.stealth.si:80/announce",
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://open.demonii.com:1337/announce"
    };

    private final SecureRandom rnd = new SecureRandom();
    private long[] lastCpu;
    private long lastProcCpu = -1;
    private long lastProcTime = -1;

    // Live visibility for Nuvio requests handled by this phone.
    private final AtomicInteger activeAddonStreams = new AtomicInteger();
    private final AtomicLong addonBytesSentTotal = new AtomicLong();
    private final AtomicLong addonBytesSentThisRequest = new AtomicLong();
    private final AtomicLong addonProbeRequests = new AtomicLong();
    /** One-use preflight tokens minted by /play, so only Nuvio's resolver probe is synthetic. */
    private final Map<String, Long> addonProbeTokens = new ConcurrentHashMap<>();
    // Reuse one FFmpeg/HLS process when Nuvio validates a source and the webOS player opens it.
    private final Map<String, String> addonHlsSessionsBySource = new ConcurrentHashMap<>();
    // Source resolution mutates torrent selection and shared addon diagnostics. Serialize this
    // control path; HLS segment GETs use /api/hls and remain concurrent.
    private final Object addonPlaybackResolutionLock = new Object();
    private final ThreadLocal<Long> addonRequestContext = new ThreadLocal<>();
    private final ThreadLocal<AtomicLong> addonRequestBytes = new ThreadLocal<>();
    private final ThreadLocal<Boolean> addonRequestHasHls = new ThreadLocal<>();
    private final AtomicLong addonRequestSequence = new AtomicLong();
    private volatile long lastAddonRequestId;
    private volatile long lastAddonRequestStartedAt;
    private volatile long lastAddonRequestStageAt;
    private volatile String lastAddonRequestStage = "Nenhuma requisição em andamento";
    private volatile boolean lastAddonRequestInFlight;
    private final AtomicLong addonPlayRequests = new AtomicLong();
    // Source discovery is separate from playback: Nuvio can ask for /stream before
    // any /play request exists. Keep those lookups visible in the dashboard too.
    private final AtomicLong betorDiscoveryRequests = new AtomicLong();
    private volatile long lastBetorDiscoveryAt;
    private volatile long lastBetorDiscoveryDurationMs;
    private volatile String lastBetorDiscoveryType = "";
    private volatile String lastBetorDiscoveryId = "";
    private volatile String lastBetorDiscoveryStatus = "Nenhuma consulta de fontes BeTor recebida";
    private volatile String lastBetorDiscoveryError = "";
    private volatile int lastBetorDiscoveryCandidateCount;
    private volatile int lastBetorDiscoveryReturnedStreams;
    private volatile int lastBetorDiscoveryRejectedEpisodeFiles;
    private final AtomicLong addonPlayNuvioRequests = new AtomicLong();
    private final AtomicLong addonPlayGstreamerRequests = new AtomicLong();
    private volatile long lastAddonPlayRequestAt;
    private volatile String lastAddonPlayMethod = "";
    private volatile String lastAddonPlayUserAgent = "";
    private volatile String lastAddonPlayRange = "";
    private volatile long lastAddonProbeAt;
    private volatile long lastAddonRequestAt;
    private volatile long lastAddonRequestEndedAt;
    private volatile String lastAddonHash = "";
    private volatile String lastAddonFile = "";
    private volatile String lastAddonStatus = "Nenhuma requisicao do Nuvio recebida";
    private volatile String lastAddonError = "";
    private volatile String lastAddonTaskStatus = "";
    private volatile String lastAddonMediaType = "";
    private volatile boolean lastAddonConversion;
    private volatile String lastAddonDeliveryMode = "";
    private volatile boolean lastAddonTorrentComplete;
    private volatile long lastAddonTorrentBytes;
    private volatile long lastAddonFileBytes;
    private volatile long lastAddonContiguousBytes;
    private volatile long lastAddonSourceLength;
    private volatile boolean lastAddonSourceExists;
    private volatile String lastAddonHlsSessionId = "";

    // HLS request telemetry: separates redirect failure from playlist/segment failures.
    private final AtomicInteger hlsPlaylistRequests = new AtomicInteger();
    private final AtomicInteger hlsSegmentRequests = new AtomicInteger();
    private final AtomicInteger hls503PlaylistResponses = new AtomicInteger();
    private final AtomicInteger hls503SegmentResponses = new AtomicInteger();
    private final AtomicInteger hlsStartupWaitingPlaylistResponses = new AtomicInteger();
    private volatile String lastHlsResponseReason = "";
    private volatile long lastHlsRequestAt;
    private volatile int lastHlsResponseStatus;
    private volatile long lastHlsStartupWaitMs;
    private volatile String lastHlsRequest = "";
    private volatile String lastHlsUserAgent = "";
    private volatile String lastHlsRequestPath = "";
    private volatile String lastHlsRequestRange = "";
    private volatile String lastHlsRequestHost = "";
    private volatile String lastHlsRequestForwardedProto = "";
    private volatile String lastHlsRequestRefererPath = "";
    private volatile long lastHlsPlaylistBytes;
    private volatile int lastHlsPlaylistSegmentCount;
    private volatile String lastHlsPlaylistFirstSegmentUrl = "";
    private volatile String lastHlsPlaylistPreview = "";
    private volatile String lastHlsPlaylistContentType = "application/vnd.apple.mpegurl";
    private volatile boolean lastHlsPlaylistHasHeader;
    private volatile boolean lastHlsPlaylistHasExtInf;

    public WebApi(Context ctx, HttpServer[] serverRef) {
        this.ctx = ctx.getApplicationContext();
        this.serverRef = serverRef;
        this.rootApi = new RootApi(ctx);
        this.webDavHandler = new WebDavHandler(ctx);
        this.sessionPrefs = this.ctx.getSharedPreferences("web_sessions", Context.MODE_PRIVATE);
        // Session tokens used to live only in RAM. A service restart (or Android killing
        // the process while the screen was off) silently logged the browser out and made
        // the Torrent Player pop the PIN/password dialog again. Persist them so the 30-day
        // cookie actually behaves like a 30-day session.
        try {
            Set<String> saved = sessionPrefs.getStringSet("tokens", Collections.<String>emptySet());
            if (saved != null) for (String t : saved) if (t != null && !t.isEmpty()) tokens.add(t);
        } catch (Throwable ignored) { }
    }

    private void saveSessions() {
        try {
            // commit() (not apply()) so a token survives Android killing the process
            // immediately after a login while the screen is off.
            sessionPrefs.edit().putStringSet("tokens", new HashSet<String>(tokens)).commit();
        } catch (Throwable ignored) { }
    }

    @Override
    public void handle(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String p = req.path;
        if (p != null && p.startsWith("/api/hls/")) {
            String resource = p.substring("/api/hls/".length());
            if ("index.m3u8".equals(resource) || isHlsSegmentName(resource)) {
                req.query.put("_nx_original_path", java.util.Collections.singletonList(p));
                req.query.put("file", java.util.Collections.singletonList(resource));
                req.path = "/api/hls";
                p = req.path;
            }
        }
        if (p.equals("/addon") || p.startsWith("/addon/")) {
            if (handleAddon(req, res, p)) return;
        }
        if (p.equals("/dav") || p.startsWith("/dav/")) {
            webDavHandler.handle(req, res);
            return;
        }
        if (p.equals("/rest/1.0") || p.startsWith("/rest/1.0/")) {
            // Real-Debrid compatible API: needs the API key (Bearer / X-Api-Key / ?token=) or a session cookie.
            if (!authorized(req)) {
                res.header("WWW-Authenticate", "Bearer realm=\"NexShare\"");
                res.header("Access-Control-Allow-Origin", "*");
                res.error(401, "bad_token");
                return;
            }
            handleDebridRest(req, res);
            return;
        }
        if (Settings.webdavEnabled(ctx)) {
            String m = req.method;
            boolean davMethod = "OPTIONS".equals(m) || "PROPFIND".equals(m) || "PROPPATCH".equals(m) ||
                    "MKCOL".equals(m) || "COPY".equals(m) || "MOVE".equals(m) ||
                    "LOCK".equals(m) || "UNLOCK".equals(m) ||
                    // Windows can mount the server root instead of /dav/. In that case
                    // creating/renaming/deleting a file uses PUT/DELETE on the root URL.
                    // Without these two the PROPFIND works but every write returns 404.
                    "PUT".equals(m) || "DELETE".equals(m);
            boolean davGet = ("GET".equals(m) || "HEAD".equals(m)) && isDavClient(req);
            if ((davMethod || davGet) && !p.startsWith("/api/")) {
                webDavHandler.handle(req, res);
                return;
            }
        }
        if (p.equals("/robots.txt")) {
            res.header("Cache-Control", "public, max-age=86400");
            res.text(200, "text/plain; charset=utf-8", "User-agent: *\nDisallow: /\n");
            return;
        }
        if (p.equals("/.well-known/security.txt")) {
            res.header("Cache-Control", "public, max-age=86400");
            res.text(200, "text/plain; charset=utf-8",
                "Contact: https://github.com/meteloko01-ux/NexShare/security\nExpires: 2027-12-30T23:59:59.000Z\nPreferred-Languages: pt, en\n");
            return;
        }
        if (p.equals("/api/cert")) {
            serveCert(res);
            return;
        }
        if (p.equals("/api/webdav/reg")) {
            serveWebdavReg(res);
            return;
        }
        if (!p.startsWith("/api/")) {
            serveAsset(p, res);
            return;
        }
        if (p.startsWith("/api/root/")) {
            if (!authorized(req)) { res.error(401, "unauthorized"); return; }
            if (rootApi.handle(req, res)) return;
        }
        if (p.equals("/api/login")) {
            login(req, res);
            return;
        }
        if (p.equals("/api/session")) {
            JSONObject o = new JSONObject();
            boolean isAuth = authorized(req);
            put(o, "auth", isAuth);
            put(o, "pinRequired", Settings.authRequired(ctx));
            put(o, "authMode", Settings.authMode(ctx));
            put(o, "username", Settings.username(ctx));
            put(o, "server", Build.MODEL);
            put(o, "flavor", Flavor.ROOT ? "root" : "normal");
            put(o, "version", Flavor.VERSION);
            put(o, "root", Flavor.ROOT && RootShell.available());
            put(o, "webdavEnabled", Settings.webdavEnabled(ctx));
            put(o, "backgroundRun", Settings.backgroundRunEnabled(ctx));
            put(o, "bootStart", Settings.bootStartEnabled(ctx));
            if (isAuth) {
                put(o, "token", getOrCreateStreamToken());
                put(o, "apiKey", Settings.apiKey(ctx));
                put(o, "tunnelUrl", tunnelPublicUrl());
                put(o, "davUrl", davUrl(false));
                put(o, "davHttpsUrl", davUrl(true));
            }
            res.json(200, o.toString());
            return;
        }
        if (p.equals("/api/webdav/status")) {
            if (!authorized(req)) { res.error(401, "unauthorized"); return; }
            webdavStatus(res);
            return;
        }
        if (p.equals("/api/webdav/health")) {
            if (!authorized(req)) { res.error(401, "unauthorized"); return; }
            webdavHealth(res);
            return;
        }
        if (p.equals("/api/addon/health")) {
            if (!authorized(req)) { res.error(401, "unauthorized"); return; }
            addonHealth(req, res);
            return;
        }
        if (p.equals("/api/addon/activity")) {
            if (!authorized(req)) { res.error(401, "unauthorized"); return; }
            addonActivity(res);
            return;
        }
        if (p.equals("/api/webdav/toggle")) {
            if (!authorized(req)) { res.error(401, "unauthorized"); return; }
            webdavToggle(req, res);
            return;
        }
        if (!authorized(req)) {
            // Preserve the failed HLS hop in diagnostics instead of making a TV-side
            // token rejection look identical to a redirect that was never followed.
            if ("/api/hls".equals(p)) {
                String requestedFile = req.param("file");
                if (requestedFile == null || requestedFile.isEmpty()) requestedFile = "index.m3u8";
                beginHlsRequest(req, requestedFile);
                completeHlsRequest(401);
            }
            res.error(401, "unauthorized");
            return;
        }
        switch (p) {
            case "/api/logout": tokens.remove(req.cookie("ns_token")); saveSessions(); res.json(200, "{}"); break;
            case "/api/roots": roots(res); break;
            case "/api/list": list(req, res); break;
            case "/api/search": search(req, res); break;
            case "/api/media": media(req, res); break;
            case "/api/file": file(req, res); break;
            case "/api/live": live(req, res); break;
            case "/api/live/start": liveStart(req, res); break;
            case "/api/live/stop": liveStop(req, res); break;
            case "/api/hls": hls(req, res); break;
            case "/api/player/open": playerOpen(req, res); break;
            case "/api/hash": hash(req, res); break;
            case "/api/thumb": thumb(req, res); break;
            case "/api/image": image(req, res); break;
            case "/api/zip": zip(req, res); break;
            case "/api/upload": upload(req, res); break;
            case "/api/mkdir": mkdir(req, res); break;
            case "/api/rename": rename(req, res); break;
            case "/api/delete": delete(req, res); break;
            case "/api/move": copyMove(req, res, true); break;
            case "/api/copy": copyMove(req, res, false); break;
            case "/api/system": system(res); break;
            case "/api/wallpaper": setWallpaper(req, res); break;
            case "/api/tunnel/status": tunnelStatus(res); break;
            case "/api/tunnel/start": tunnelStart(req, res); break;
            case "/api/tunnel/stop": TunnelManager.get(ctx).stop(); Settings.setTunnel(ctx, "off", Settings.tunnelToken(ctx)); tunnelStatus(res); break;
            case "/api/tunnel/diagnose": res.json(200, TunnelManager.get(ctx).diagnose().toString()); break;
            case "/api/dl/list": dlList(req, res); break;
            case "/api/dl/add": dlAdd(req, res); break;
            case "/api/dl/torrent": dlTorrent(req, res); break;
            case "/api/dl/pc": dlPc(req, res); break;
            case "/api/dl/pause": DownloadManager.get(ctx).pause(req.param("id")); dlList(req, res); break;
            case "/api/dl/resume": DownloadManager.get(ctx).resume(req.param("id")); dlList(req, res); break;
            case "/api/dl/remove": DownloadManager.get(ctx).remove(req.param("id"), "1".equals(req.param("files"))); dlList(req, res); break;
            case "/api/dl/clear": DownloadManager.get(ctx).clearFinished(); dlList(req, res); break;
            case "/api/archive/list": archiveList(req, res); break;
            case "/api/archive/find": archiveFind(req, res); break;
            case "/api/archive/extract": archiveExtract(req, res); break;
            case "/api/archive/status": archiveStatus(req, res); break;
            case "/api/archive/cancel": ArchiveManager.cancel(req.param("id")); res.json(200, "{\"ok\":true}"); break;
            case "/api/remux": remuxStart(req, res); break;
            case "/api/remux/status": remuxStatus(req, res); break;
            case "/api/remux/file": remuxFile(req, res); break;
            case "/api/remux/remove": MediaRemux.remove(req.param("id")); res.json(200, "{\"ok\":true}"); break;
            case "/api/debrid/unrestrict": debridUnrestrict(req, res); break;
            case "/api/debrid/files": debridFiles(req, res); break;
            case "/api/debrid/prioritize": debridPrioritize(req, res); break;
            case "/api/debrid/select": debridSelect(req, res); break;
            case "/api/addon/test": addonTest(req, res); break;
            case "/api/addon/settings": addonSettings(req, res); break;
            case "/api/addon/clear-cache": addonClearCache(req, res); break;
            case "/api/addon/cleanup": addonCleanup(req, res); break;
            case "/api/storage/temp/list": storageTempList(res); break;
            case "/api/storage/temp/delete": storageTempDelete(req, res); break;
            case "/api/webdav/health": webdavHealth(res); break;
            case "/api/tunnel/test-token": tunnelTestToken(req, res); break;
            case "/api/debrid/rotatekey": debridRotateKey(res); break;
            case "/api/update/check": checkUpdate(res); break;
            case "/api/update/install": installUpdate(req, res); break;
            case "/api/update/status": updateStatus(res); break;
            case "/api/update/auto": updateAuto(req, res); break;
            case "/api/server/lifecycle": serverLifecycle(req, res); break;
            case "/api/diag": diag(res); break;
            default: res.error(404, "not found");
        }
    }

    /** Windows/macOS WebDAV clients send these headers when browsing a mounted root. */
    private static boolean isDavClient(HttpServer.Request req) {
        String translate = req.header("translate");
        if (translate != null && "f".equalsIgnoreCase(translate)) return true;
        String ua = req.header("user-agent");
        if (ua == null) return false;
        String s = ua.toLowerCase(Locale.ROOT);
        return s.contains("webdav") || s.contains("davclnt") || s.contains("mini-redir")
                || s.contains("gvfs") || s.contains("davfs");
    }

    // ---------- auth ----------

    private boolean authorized(HttpServer.Request req) {
        if (!Settings.authRequired(ctx)) return true;
        String apiKey = Settings.apiKey(ctx);
        String pin = Settings.pin(ctx);

        String t = req.cookie("ns_token");
        if (t != null && tokens.contains(t)) return true;

        String paramToken = req.param("token");
        if (paramToken == null) paramToken = req.param("t");
        if (paramToken == null) paramToken = req.param("apikey");
        if (paramToken != null && !paramToken.isEmpty()) {
            if (tokens.contains(paramToken) || paramToken.equals(apiKey)) return true;
            if (Settings.MODE_PIN.equals(Settings.authMode(ctx)) && paramToken.equals(pin)) return true;
        }

        String headerKey = req.header("x-api-key");
        if (headerKey != null && headerKey.trim().equals(apiKey)) return true;

        String authHeader = req.header("authorization");
        if (authHeader != null) {
            String ah = authHeader.trim();
            if (ah.regionMatches(true, 0, "Bearer ", 0, 7)) {
                String bearer = ah.substring(7).trim();
                if (tokens.contains(bearer)) return true;
                if (bearer.equals(apiKey)) return true;
                if (Settings.MODE_PIN.equals(Settings.authMode(ctx)) && bearer.equals(pin)) return true;
                if (Settings.MODE_PASSWORD.equals(Settings.authMode(ctx)) && Settings.checkPassword(ctx, bearer)) return true;
            } else if (ah.regionMatches(true, 0, "Basic ", 0, 6)) {
                try {
                    String cred = new String(android.util.Base64.decode(ah.substring(6).trim(), android.util.Base64.DEFAULT), StandardCharsets.UTF_8);
                    int colon = cred.indexOf(':');
                    if (colon > 0) {
                        String user = cred.substring(0, colon);
                        String pass = cred.substring(colon + 1);
                        String mode = Settings.authMode(ctx);
                        if (pass.equals(apiKey)) return true;
                        if (Settings.MODE_PASSWORD.equals(mode)) {
                            if (user.equals(Settings.username(ctx)) && Settings.checkPassword(ctx, pass)) return true;
                        } else {
                            if (pass.equals(pin)) return true;
                        }
                    }
                } catch (Exception ignored) { }
            }
        }
        return false;
    }

    private void login(HttpServer.Request req, HttpServer.Response res) throws IOException {
        int now = (int) (System.currentTimeMillis() / 1000);
        int[] f = failures.get(req.remote);
        if (f != null && f[1] > now) {
            res.error(429, "locked");
            return;
        }
        JSONObject body;
        try {
            body = new JSONObject(req.bodyString(4096));
        } catch (Exception e) {
            res.error(400, "bad request");
            return;
        }
        String mode = Settings.authMode(ctx);
        boolean ok;
        if (Settings.MODE_PASSWORD.equals(mode)) {
            ok = body.optString("username").trim().equals(Settings.username(ctx))
                && Settings.checkPassword(ctx, body.optString("password"));
        } else { // pin (or none, which is already allowed by authorized())
            ok = Settings.pin(ctx).equals(body.optString("pin").trim());
        }
        if (!ok) {
            if (f == null) f = new int[2];
            f[0]++;
            if (f[0] >= 5) {
                f[0] = 0;
                f[1] = now + 60;
            }
            failures.put(req.remote, f);
            res.error(401, Settings.MODE_PASSWORD.equals(mode) ? "invalid username or password" : "wrong pin");
            return;
        }
        failures.remove(req.remote);
        byte[] b = new byte[24];
        rnd.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
        String token = sb.toString();
        tokens.add(token);
        saveSessions();
        res.header("Set-Cookie", "ns_token=" + token + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=2592000");
        JSONObject o = new JSONObject();
        put(o, "ok", true);
        put(o, "token", token);
        // Return the API key in the login response too. The browser stores it and sends
        // it as X-Api-Key on every call, so a lost/expired cookie cannot silently turn
        // the player into an endless login loop.
        put(o, "apiKey", Settings.apiKey(ctx));
        res.json(200, o.toString());
    }

    /** Stable token for stream/API links. Rotating it invalidates every saved Stremio/VLC link. */
    private String getOrCreateStreamToken() {
        return Settings.apiKey(ctx);
    }

    // ---------- static ----------

    private void serveAsset(String p, HttpServer.Response res) throws IOException {
        if (p.equals("/") || p.isEmpty()) p = "/index.html";
        if (p.contains("..")) {
            res.error(400, "bad path");
            return;
        }
        String name = "web" + p;
        byte[] data = assetCache.get(name);
        if (data == null) {
            try (InputStream in = ctx.getAssets().open(name)) {
                data = readAll(in);
                assetCache.put(name, data);
            } catch (IOException e) {
                res.error(404, "not found");
                return;
            }
        }
        // Never let a browser or reverse proxy keep an old Torrent Player after an app
        // update. The HTML also stamps every script/style URL with the running version,
        // so an old cached app.js/torrentplayer.js cannot survive a build bump.
        res.header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
        res.header("Pragma", "no-cache");
        String type = mime(p);
        if (type.startsWith("text/html")) {
            String html = new String(data, StandardCharsets.UTF_8)
                .replace("__NEXSHARE_VERSION__", Flavor.VERSION);
            data = html.getBytes(StandardCharsets.UTF_8);
            res.header("Content-Security-Policy",
                "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
                "img-src 'self' data: blob:; media-src 'self' blob:; font-src 'self' data:; " +
                "connect-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; " +
                "frame-ancestors 'self'");
        }
        res.bytes(200, type, data);
    }

    // ---------- files ----------

    private List<File> rootDirs() {
        List<File> roots = new ArrayList<>();
        roots.add(Environment.getExternalStorageDirectory());
        File[] ext = ctx.getExternalFilesDirs(null);
        for (int i = 1; ext != null && i < ext.length; i++) {
            if (ext[i] == null) continue;
            String path = ext[i].getAbsolutePath();
            int idx = path.indexOf("/Android/data");
            if (idx > 0) roots.add(new File(path.substring(0, idx)));
        }
        return roots;
    }

    private File resolve(String path) throws IOException {
        if (path == null || path.isEmpty()) throw new SecurityException("no path");
        File f = new File(path).getCanonicalFile();
        String fp = f.getPath();
        for (File r : rootDirs()) {
            String rp = r.getCanonicalPath();
            if (fp.equals(rp) || fp.startsWith(rp + "/")) return f;
        }
        throw new SecurityException("outside storage");
    }

    /**
     * Player sessions now live in internal storage, outside the public roots accepted by
     * resolve(). Allow exactly that subtree (never the rest of /data) so /api/file and the
     * remux fallback can still open the temporary file the player is downloading.
     */
    private File resolvePlayer(String path) throws IOException {
        try {
            return resolve(path);
        } catch (SecurityException e) {
            if (path == null || path.isEmpty()) throw e;
            File f = new File(path).getCanonicalFile();
            String dir = DownloadManager.get(ctx).playerDir().getCanonicalPath();
            String fp = f.getPath();
            if (fp.equals(dir) || fp.startsWith(dir + "/")) return f;
            throw e;
        }
    }

    private boolean isRoot(File f) throws IOException {
        for (File r : rootDirs()) if (r.getCanonicalPath().equals(f.getPath())) return true;
        return false;
    }

    private void roots(HttpServer.Response res) throws IOException {
        JSONArray arr = new JSONArray();
        int i = 0;
        for (File r : rootDirs()) {
            JSONObject o = new JSONObject();
            String path = r.getCanonicalPath();
            put(o, "name", i == 0 ? "Internal storage" : "SD card " + i);
            put(o, "path", path);
            try {
                StatFs st = new StatFs(path);
                put(o, "total", st.getTotalBytes());
                put(o, "free", st.getAvailableBytes());
            } catch (Exception ignored) { }
            put(o, "readable", r.listFiles() != null);
            arr.put(o);
            i++;
        }
        JSONObject out = new JSONObject();
        put(out, "roots", arr);
        res.json(200, out.toString());
    }

    private JSONObject entry(File f) {
        JSONObject o = new JSONObject();
        put(o, "name", f.getName());
        put(o, "path", f.getAbsolutePath());
        put(o, "dir", f.isDirectory());
        put(o, "size", f.isDirectory() ? 0 : f.length());
        put(o, "mtime", f.lastModified());
        put(o, "hidden", f.getName().startsWith("."));
        return o;
    }

    private void list(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File dir = resolve(req.param("path"));
        if (!dir.isDirectory()) {
            res.error(404, "not a folder");
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            List<RootIo.Entry> rootEntries = RootIo.listEntries(dir);
            if (rootEntries != null) {
                JSONArray arr = new JSONArray();
                for (RootIo.Entry re : rootEntries) {
                    JSONObject o = new JSONObject();
                    put(o, "name", re.name);
                    put(o, "path", new File(dir, re.name).getAbsolutePath());
                    put(o, "dir", re.isDir);
                    put(o, "size", re.isDir ? 0 : re.size);
                    put(o, "mtime", re.mtime);
                    put(o, "hidden", re.name.startsWith("."));
                    arr.put(o);
                }
                JSONObject o = new JSONObject();
                put(o, "path", dir.getPath());
                put(o, "parent", isRoot(dir) ? JSONObject.NULL : dir.getParent());
                put(o, "entries", arr);
                res.json(200, o.toString());
                return;
            }
            res.error(403, "no_permission");
            return;
        }
        JSONArray arr = new JSONArray();
        for (File f : files) arr.put(entry(f));
        JSONObject o = new JSONObject();
        put(o, "path", dir.getPath());
        put(o, "parent", isRoot(dir) ? JSONObject.NULL : dir.getParent());
        put(o, "entries", arr);
        res.json(200, o.toString());
    }

    private void search(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File dir = resolve(req.param("path"));
        String q = req.param("q") == null ? "" : req.param("q").toLowerCase(Locale.ROOT);
        JSONArray arr = new JSONArray();
        if (!q.isEmpty()) walkSearch(dir, q, arr, 0);
        JSONObject o = new JSONObject();
        put(o, "entries", arr);
        res.json(200, o.toString());
    }

    private void walkSearch(File dir, String q, JSONArray out, int depth) {
        File[] files = dir.listFiles();
        if (files == null || depth > 12) return;
        for (File f : files) {
            if (out.length() >= 500) return;
            if (f.getName().toLowerCase(Locale.ROOT).contains(q)) out.put(entry(f));
            if (f.isDirectory() && !f.getName().equals("Android")) walkSearch(f, q, out, depth + 1);
        }
    }

    /** Recent photos and videos from the usual camera / picture folders, newest first. */
    private void media(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String type = req.param("type") == null ? "all" : req.param("type");
        File base = Environment.getExternalStorageDirectory();
        List<File> found = new ArrayList<>();
        for (String d : new String[]{"DCIM", "Pictures", "Movies", "Music", "Download", "Recordings"}) collectMedia(new File(base, d), type, found, 0);
        Collections.sort(found, new Comparator<File>() {
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        JSONArray arr = new JSONArray();
        for (int i = 0; i < found.size() && i < 2000; i++) arr.put(entry(found.get(i)));
        JSONObject o = new JSONObject();
        put(o, "entries", arr);
        res.json(200, o.toString());
    }

    private void collectMedia(File dir, String type, List<File> out, int depth) {
        File[] files = dir.listFiles();
        if (files == null || depth > 6) return;
        for (File f : files) {
            if (f.getName().startsWith(".")) continue;
            if (f.isDirectory()) collectMedia(f, type, out, depth + 1);
            else {
                String m = mime(f.getName());
                boolean img = m.startsWith("image/"), vid = m.startsWith("video/"), aud = m.startsWith("audio/");
                if ((type.equals("image") && img) || (type.equals("video") && vid) || (type.equals("audio") && aud)
                    || (type.equals("all") && (img || vid))) out.add(f);
            }
        }
    }

    /**
     * Live fragmented-MP4 output. ffmpeg reads only downloaded, contiguous bytes from the
     * selected torrent file and writes MP4 fragments as it goes; this is the Torrent Player's
     * real-time path for MKV/AVI/TS and for files whose audio codec the browser cannot decode.
     */
    private void live(HttpServer.Request req, HttpServer.Response res) throws IOException {
        live(req, res, resolvePlayer(req.param("path")));
    }

    private void live(HttpServer.Request req, HttpServer.Response res, File f) throws IOException {
        DownloadManager.StreamRef stream = DownloadManager.get(ctx).locateTorrentFile(f);
        live(req, res, f, stream);
    }

    private void live(HttpServer.Request req, HttpServer.Response res, File f,
                      DownloadManager.StreamRef stream) throws IOException {
        if (!f.isFile() && stream != null) {
            long until = System.currentTimeMillis() + 5000;
            while (!f.isFile() && System.currentTimeMillis() < until) {
                try { Thread.sleep(100); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (!f.isFile()) {
            if (stream != null) res.header("Retry-After", "2");
            res.error(stream == null ? 404 : 503, stream == null ? "not found" : "arquivo ainda sendo criado");
            return;
        }
        if (!LiveRemux.available(ctx)) {
            res.error(501, "conversao ao vivo indisponivel neste aparelho");
            return;
        }
        res.header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
        res.header("Accept-Ranges", "none");
        res.header("Content-Disposition", "inline");
        OutputStream out = trackAddonOutput(req, res.begin(200, "video/mp4", -1));
        if ("HEAD".equals(req.method)) return;
        // Keep the auto-updater away while this long-lived fallback stream is open.
        TransferTracker.onTransferStart();
        try {
            LiveRemux.stream(ctx, f, stream, out);
        } catch (Throwable t) {
            Log.w("NexShareLive", "live stream ended: " + t.getMessage());
        } finally {
            TransferTracker.onTransferEnd();
        }
    }

    /**
     * Starts a segmented HLS conversion for one selected torrent file. The response is only
     * sent after the first segment exists, so the player does not open an empty playlist.
     */
    private void liveStart(HttpServer.Request req, HttpServer.Response res) throws IOException {
        JSONObject body;
        try {
            body = new JSONObject(req.bodyString(8192));
        } catch (Exception e) {
            res.error(400, "bad request");
            return;
        }
        String id = body.optString("id");
        int index = body.optInt("index", -1);
        DownloadManager dm = DownloadManager.get(ctx);
        DownloadManager.Task t = dm.getTask(id);
        if (t == null) {
            res.error(404, "task not found");
            return;
        }
        TorrentEngine te = dm.torrentEngine();
        if (te == null) {
            res.error(503, "torrent engine indisponível");
            return;
        }
        List<JSONObject> files = te.listFiles(t);
        if (index < 0 || index >= files.size()) {
            res.error(400, "arquivo inválido");
            return;
        }
        if (!LiveRemux.available(ctx)) {
            res.error(501, "conversão ao vivo indisponível neste aparelho");
            return;
        }
        if (t.dest == null || t.dest.isEmpty()) {
            res.error(500, "pasta do torrent indisponível");
            return;
        }
        File baseDir = new File(t.dest);
        File f;
        try {
            f = new File(baseDir, files.get(index).optString("path")).getCanonicalFile();
            String rootPath = baseDir.getCanonicalPath() + File.separator;
            if (!f.getPath().startsWith(rootPath)) {
                res.error(400, "arquivo inválido");
                return;
            }
        } catch (IOException e) {
            res.error(400, "arquivo inválido");
            return;
        }
        te.prioritizeFile(t, index, true);
        dm.resume(t.id);
        if (!f.isFile()) {
            long until = System.currentTimeMillis() + 8000L;
            while (!f.isFile() && System.currentTimeMillis() < until) {
                try { Thread.sleep(100L); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (!f.isFile()) {
            res.error(503, "o arquivo ainda está sendo criado pelo torrent");
            return;
        }
        DownloadManager.StreamRef ref = dm.locateTorrentFile(f);
        LiveHls.Session session;
        try {
            session = LiveHls.start(ctx, f, ref);
        } catch (Throwable e) {
            res.error(500, "conversão ao vivo falhou: " + e.getMessage());
            return;
        }
        String token = getOrCreateStreamToken();
        String playlist = "/api/hls/index.m3u8?session=" + encodeQuery(session.id)
            + "&token=" + encodeQuery(token);
        JSONObject o = new JSONObject();
        put(o, "session", session.id);
        put(o, "playlist", playlist);
        put(o, "live", true);
        res.json(200, o.toString());
    }

    private void liveStop(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String id = req.param("session");
        if (id == null || id.isEmpty()) {
            try {
                JSONObject body = new JSONObject(req.bodyString(4096));
                id = body.optString("session");
            } catch (Exception ignored) { }
        }
        LiveHls.stop(id);
        res.json(200, "{\"ok\":true}");
    }

    private static boolean isHlsSegmentName(String name) {
        if (name == null || name.length() != 12
                || !name.startsWith("seg") || !name.endsWith(".ts")) return false;
        for (int i = 3; i < 9; i++) {
            char c = name.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private void beginHlsRequest(HttpServer.Request req, String name) {
        boolean playlist = "index.m3u8".equals(name);
        boolean segment = isHlsSegmentName(name);
        if (playlist) hlsPlaylistRequests.incrementAndGet();
        else if (segment) hlsSegmentRequests.incrementAndGet();

        String method = req == null || req.method == null ? "GET" : req.method;
        lastHlsRequest = method + " " + (playlist ? "playlist" :
            (segment ? "segment " + name : "invalid resource"));
        String ua = req == null ? null : req.header("user-agent");
        lastHlsUserAgent = ua == null ? "" : ua.substring(0, Math.min(ua.length(), 180));
        String originalHlsPath = req == null ? null : req.param("_nx_original_path");
        lastHlsRequestPath = originalHlsPath != null ? originalHlsPath
            : (req == null || req.path == null ? "" : req.path);
        String range = req == null ? null : req.header("range");
        lastHlsRequestRange = range == null ? "" : range.substring(0, Math.min(range.length(), 120));
        String host = req == null ? null : req.header("host");
        lastHlsRequestHost = host == null ? "" : host.substring(0, Math.min(host.length(), 180));
        String forwardedProto = req == null ? null : req.header("x-forwarded-proto");
        lastHlsRequestForwardedProto = forwardedProto == null ? "" : forwardedProto.substring(0, Math.min(forwardedProto.length(), 40));
        String referer = req == null ? null : req.header("referer");
        if (referer == null) lastHlsRequestRefererPath = "";
        else {
            int queryStart = referer.indexOf('?');
            lastHlsRequestRefererPath = referer.substring(0,
                Math.min(queryStart >= 0 ? queryStart : referer.length(), 240));
        }
        lastHlsRequestAt = System.currentTimeMillis();
        lastHlsResponseStatus = 0;
        lastHlsResponseReason = "";
    }

    private void completeHlsRequest(int status) {
        completeHlsRequest(status, "");
    }

    private void completeHlsRequest(int status, String reason) {
        lastHlsResponseStatus = status;
        lastHlsResponseReason = reason == null ? "" : reason;
        if (status == 503) {
            if (lastHlsRequest.contains("playlist")) hls503PlaylistResponses.incrementAndGet();
            else if (lastHlsRequest.contains("segment")) hls503SegmentResponses.incrementAndGet();
        } else if (status == 200 && "startup_waiting_playlist".equals(lastHlsResponseReason)) {
            hlsStartupWaitingPlaylistResponses.incrementAndGet();
        }
    }

    /**
     * Serves the HLS playlist and completed MPEG-TS segments.
     *
     * A zero-segment EVENT playlist is used only as a temporary startup response.
     * Live HLS clients reload it until FFmpeg appends the first completed segment.
     */
    /** Returns an absolute origin URL so embedded HLS clients need not resolve root-relative URIs. */
    private String hlsAbsoluteOrigin(HttpServer.Request req) {
        String host = req == null ? null : req.header("host");
        if (host == null || host.trim().isEmpty()) host = MdnsResponder.HOST + ":" + ServerService.PORT;
        String proto = req == null ? null : req.header("x-forwarded-proto");
        if (proto != null && proto.contains(",")) proto = proto.substring(0, proto.indexOf(',')).trim();
        if (!"http".equalsIgnoreCase(proto) && !"https".equalsIgnoreCase(proto)) {
            proto = req != null && req.isSecure ? "https" : "http";
        }
        return proto.toLowerCase(Locale.ROOT) + "://" + host.trim();
    }

    private static String sanitizeHlsPlaylist(String value) {
        if (value == null) return "";
        String clean = value.replaceAll("(?i)([?&]token=)[^&\\s]+", "$1[redacted]");
        return clean.length() > 2400 ? clean.substring(0, 2400) : clean;
    }

    private void hls(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String name = req.param("file");
        if (name == null || name.isEmpty()) name = "index.m3u8";
        beginHlsRequest(req, name);

        LiveHls.Session session = LiveHls.get(req.param("session"));
        if (session == null) {
            completeHlsRequest(410);
            res.error(410, "sessão HLS expirou ou foi encerrada");
            return;
        }
        session.touch();
        if (session.ref != null) session.ref.touch();

        if ("index.m3u8".equals(name)) {
            session.notePlaylistRequest();
            String playlist = LiveHls.playlistText(session);
            // LG/GStreamer treats a zero-segment EVENT playlist as an invalid source
            // and does not reload it. Hold the first request until a real, atomically
            // closed segment exists. Stay below the observed ~15 s player timeout.
            long startupStartedAt = System.currentTimeMillis();
            long startupDeadline = startupStartedAt + 13_500L;
            while (playlist == null && session.processAlive()
                    && System.currentTimeMillis() < startupDeadline) {
                try { Thread.sleep(150L); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                playlist = LiveHls.playlistText(session);
            }
            lastHlsStartupWaitMs = System.currentTimeMillis() - startupStartedAt;
            if (playlist == null) {
                if (!session.processAlive()) {
                    String detail = session.errorTail();
                    completeHlsRequest(502);
                    res.error(502, "FFmpeg encerrou antes do primeiro segmento"
                        + (detail.isEmpty() ? "" : ": " + detail));
                    return;
                }
                res.header("Retry-After", "1");
                res.header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
                completeHlsRequest(503, "playlist_first_segment_timeout");
                res.error(503, "primeiro segmento HLS não ficou pronto em "
                    + lastHlsStartupWaitMs + " ms");
                return;
            }

            boolean addonPlayback = "1".equals(req.param("addon"));
            String token = getOrCreateStreamToken();
            String origin = hlsAbsoluteOrigin(req);
            StringBuilder body = new StringBuilder(playlist.length() + 512);
            int segmentUris = 0;
            String firstSegmentUrl = "";
            for (String line : playlist.split("\n", -1)) {
                String trimmed = line.trim();
                if (isHlsSegmentName(trimmed)) {
                    StringBuilder segmentUrl = new StringBuilder(origin)
                        .append("/api/hls/").append(trimmed)
                        .append("?session=").append(encodeQuery(session.id))
                        .append("&token=").append(encodeQuery(token));
                    if (addonPlayback) segmentUrl.append("&addon=1");
                    String absoluteUrl = segmentUrl.toString();
                    if (firstSegmentUrl.isEmpty()) firstSegmentUrl = absoluteUrl;
                    body.append(absoluteUrl);
                    segmentUris++;
                } else {
                    body.append(line);
                }
                body.append('\n');
            }
            String playlistBody = body.toString();
            session.notePlaylistManifest(playlistBody);
            lastHlsPlaylistBytes = playlistBody.getBytes(StandardCharsets.UTF_8).length;
            lastHlsPlaylistSegmentCount = segmentUris;
            lastHlsPlaylistFirstSegmentUrl = sanitizeHlsPlaylist(firstSegmentUrl);
            lastHlsPlaylistPreview = sanitizeHlsPlaylist(playlistBody);
            lastHlsPlaylistHasHeader = playlistBody.startsWith("#EXTM3U");
            lastHlsPlaylistHasExtInf = playlistBody.contains("#EXTINF:");
            res.header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
            res.header("Access-Control-Allow-Origin", "*");
            completeHlsRequest(200, "startup_playlist_ready");
            if ("HEAD".equalsIgnoreCase(req.method)) {
                long length = playlistBody.getBytes(StandardCharsets.UTF_8).length;
                res.begin(200, "application/vnd.apple.mpegurl", length);
            } else {
                res.text(200, "application/vnd.apple.mpegurl", playlistBody);
            }
            return;
        }

        if (!isHlsSegmentName(name)) {
            completeHlsRequest(400);
            res.error(400, "arquivo inválido");
            return;
        }
        session.noteSegmentRequest(name);
        File segment = session.segment(name);
        long waitUntil = System.currentTimeMillis() + 8000L;
        while (!segment.isFile() && session.processAlive()
                && System.currentTimeMillis() < waitUntil) {
            try { Thread.sleep(100L); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!segment.isFile()) {
            if (session.processAlive()) {
                res.header("Retry-After", "1");
                res.header("Cache-Control", "no-store");
                completeHlsRequest(503, "segment_file_missing_after_wait");
                session.noteSegmentResponse(name, 503, 0L);
                res.error(503, "segmento ainda está sendo gerado");
            } else {
                completeHlsRequest(410);
                session.noteSegmentResponse(name, 410, 0L);
                res.error(410, "segmento não existe mais; sessão encerrada");
            }
            return;
        }
        long len = segment.length();
        if (len <= 0) {
            int status = session.processAlive() ? 503 : 410;
            if (status == 503) {
                res.header("Retry-After", "1");
                res.header("Cache-Control", "no-store");
            }
            completeHlsRequest(status, status == 503 ? "segment_zero_length" : "segment_empty_after_session_end");
            session.noteSegmentResponse(name, status, 0L);
            res.error(status, "segmento vazio ou ainda não finalizado");
            return;
        }
        long start = 0, end = len - 1;
        boolean partial = false;
        String range = req.header("range");
        if (range != null && range.startsWith("bytes=") && !range.contains(",")) {
            String[] values = range.substring(6).split("-", -1);
            try {
                if (values[0].isEmpty()) start = Math.max(0, len - Long.parseLong(values[1]));
                else {
                    start = Long.parseLong(values[0]);
                    if (!values[1].isEmpty()) end = Math.min(Long.parseLong(values[1]), len - 1);
                }
                partial = true;
            } catch (NumberFormatException | ArrayIndexOutOfBoundsException ignored) { }
            if (start >= len || start > end) {
                res.header("Content-Range", "bytes */" + len);
                completeHlsRequest(416);
                session.noteSegmentResponse(name, 416, 0L);
                res.error(416, "range inválido");
                return;
            }
        }
        long count = end - start + 1;
        res.header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
        res.header("Accept-Ranges", "bytes");
        res.header("Access-Control-Allow-Origin", "*");
        if (partial) res.header("Content-Range", "bytes " + start + "-" + end + "/" + len);
        int responseStatus = partial ? 206 : 200;
        completeHlsRequest(responseStatus);
        if ("HEAD".equalsIgnoreCase(req.method)) {
            res.begin(responseStatus, "video/mp2t", count);
            session.noteSegmentResponse(name, responseStatus, 0L);
            return;
        }
        OutputStream output = trackAddonOutput(req,
            res.begin(responseStatus, "video/mp2t", count));
        try (RandomAccessFile raf = new RandomAccessFile(segment, "r")) {
            raf.seek(start);
            byte[] buffer = new byte[64 * 1024];
            long left = count;
            long delivered = 0L;
            while (left > 0) {
                int n = raf.read(buffer, 0, (int) Math.min(buffer.length, left));
                if (n <= 0) break;
                output.write(buffer, 0, n);
                left -= n;
                delivered += n;
            }
            output.flush();
            session.noteSegmentResponse(name, responseStatus, delivered, len);
        } catch (IOException e) {
            session.noteSegmentResponse(name, 499, 0L);
            throw e;
        }
    }

    private static String readSmallText(File f, int max) {
        if (f == null || !f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f); ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bo.size() + n > max) break;
                bo.write(buf, 0, n);
            }
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** Counts actual addon media bytes and associates HLS segments with their session. */
    private OutputStream trackAddonOutput(HttpServer.Request req, OutputStream raw) {
        boolean addonUrl = req != null && req.path != null && req.path.startsWith("/addon/");
        boolean addonHlsSegment = req != null && "/api/hls".equals(req.path)
            && "1".equals(req.param("addon")) && req.param("file") != null
            && req.param("file").endsWith(".ts");
        if (!addonUrl && !addonHlsSegment) return raw;
        final LiveHls.Session hlsSession = addonHlsSegment
            ? LiveHls.get(req.param("session")) : null;
        return new FilterOutputStream(raw) {
            @Override public void write(int value) throws IOException {
                out.write(value);
                addonBytesSentTotal.incrementAndGet();
                if (hlsSession != null) {
                    hlsSession.addHttpBytes(1);
                    lastAddonStatus = "HLS ativo: enviados " + hlsSession.httpBytesSent()
                        + " bytes de segmentos";
                } else if (addonUrl) {
                    long sent = addAddonRequestBytes(1L);
                    lastAddonStatus = "NexShare enviou " + sent + " bytes nesta conexão";
                }
            }
            @Override public void write(byte[] buffer, int offset, int length) throws IOException {
                out.write(buffer, offset, length);
                if (length <= 0) return;
                addonBytesSentTotal.addAndGet(length);
                if (hlsSession != null) {
                    hlsSession.addHttpBytes(length);
                    lastAddonStatus = "HLS ativo: enviados " + hlsSession.httpBytesSent()
                        + " bytes de segmentos";
                } else if (addonUrl) {
                    long sent = addAddonRequestBytes(length);
                    lastAddonStatus = "NexShare enviou " + sent + " bytes nesta conexão";
                }
            }
        };
    }

    private void file(HttpServer.Request req, HttpServer.Response res) throws IOException {
        file(req, res, resolvePlayer(req.param("path")));
    }

    private void file(HttpServer.Request req, HttpServer.Response res, File f) throws IOException {
        DownloadManager.StreamRef stream = "1".equals(req.param("dl")) ? null : DownloadManager.get(ctx).locateTorrentFile(f);
        file(req, res, f, stream);
    }

    private void file(HttpServer.Request req, HttpServer.Response res, File f,
                      DownloadManager.StreamRef stream) throws IOException {
        if (stream != null) stream.touch();
        // A torrent file may not have been created on disk yet when the player asks for it.
        // attach=1 downloads through the same awaited-piece stream; dl=1 is plain file mode.
        boolean attach = "1".equals(req.param("dl")) || "1".equals(req.param("attach"));
        if (!f.isFile() && stream != null) {
            long until = System.currentTimeMillis() + 5000;
            while (!f.isFile() && System.currentTimeMillis() < until) {
                try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        }
        if (!f.isFile()) {
            if (stream != null) res.header("Retry-After", "2");
            res.error(stream == null ? 404 : 503, stream == null ? "not found" : "arquivo ainda sendo criado");
            return;
        }
        long len = f.length();
        if (stream != null && stream.size() > len) len = stream.size();
        long start = 0, end = len - 1;
        boolean partial = false;
        String range = req.header("range");
        if (range != null && range.startsWith("bytes=") && !range.contains(",")) {
            String[] r = range.substring(6).split("-", -1);
            try {
                if (r[0].isEmpty()) {
                    start = Math.max(0, len - Long.parseLong(r[1]));
                } else {
                    start = Long.parseLong(r[0]);
                    if (!r[1].isEmpty()) end = Math.min(Long.parseLong(r[1]), len - 1);
                }
                partial = true;
            } catch (NumberFormatException ignored) { }
            if (start >= len || start > end) {
                res.header("Content-Range", "bytes */" + len);
                res.error(416, "bad range");
                return;
            }
        }
        res.header("Accept-Ranges", "bytes");
        if (stream != null) res.header("Cache-Control", "no-store");
        res.header("Last-Modified", HttpServer.httpDate(f.lastModified()));
        String fmime = mime(f.getName());
        // Never render HTML/SVG/JS from the storage inline on the app's own origin: that is how
        // a shared folder becomes a phishing page or steals the session cookie.
        boolean risky = fmime.startsWith("text/html") || fmime.contains("svg") || fmime.contains("javascript");
        String disp = (attach || risky) ? "attachment" : "inline";
        res.header("Content-Disposition", disp + "; filename*=UTF-8''" + URLEncoder.encode(f.getName(), "UTF-8").replace("+", "%20"));
        if (partial) res.header("Content-Range", "bytes " + start + "-" + end + "/" + len);
        long count = end - start + 1;
        OutputStream out = trackAddonOutput(req, res.begin(partial ? 206 : 200, fmime, Math.max(count, 0)));
        if ("HEAD".equals(req.method) || len == 0) return;
        TransferTracker.onTransferStart();
        try {
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                raf.seek(start);
                InputStream in = java.nio.channels.Channels.newInputStream(raf.getChannel());
                pumpFile(in, out, start, count, stream);
            } catch (IOException e) {
                if (RootIo.isAvailable()) {
                    try (InputStream in = RootIo.openInputStream(f, start)) {
                        pumpFile(in, out, start, count, stream);
                    }
                } else {
                    throw e;
                }
            }
        } finally {
            TransferTracker.onTransferEnd();
        }
    }

    /**
     * Copies a byte range to the client. When the file belongs to a torrent that is still
     * downloading, writes only what is already on disk and waits for the pieces being read,
     * so VLC/the browser can start playback immediately (debrid-style streaming).
     */
    private void pumpFile(InputStream in, OutputStream out, long start, long count, DownloadManager.StreamRef ref) throws IOException {
        long pos = start;
        long left = count;
        // fileDownloaded() is an aggregate across pieces and can include holes. For playback
        // from a byte offset, only contiguous bytes from the beginning of the file are safe.
        if (ref != null && ref.contiguous() - start >= count) ref = null;
        long avail = ref == null ? Long.MAX_VALUE : ref.contiguous();
        long stalledSince = 0;
        byte[] buf = new byte[65536];
        while (left > 0) {
            if (ref != null) ref.touch();
            int want = buf.length;
            if (ref != null) {
                long now = ref.contiguous();
                if (now > avail) { avail = now; stalledSince = 0; }
                long ready = avail - pos;
                if (ready <= 0) {
                    if (stalledSince == 0) stalledSince = System.currentTimeMillis();
                    if (System.currentTimeMillis() - stalledSince > 60000) break; // stalled swarm: end the stream
                    try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                    continue;
                }
                want = (int) Math.min(want, ready);
            }
            int n = in.read(buf, 0, (int) Math.min(want, left));
            if (n < 0) break;
            out.write(buf, 0, n);
            left -= n;
            pos += n;
        }
        out.flush();
    }

    /**
     * SHA-256 of a file on the phone, so the PC can prove the copy it received is byte
     * identical before the phone deletes anything. Results are cached by path+size+mtime.
     */
    private void hash(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File f = resolve(req.param("path"));
        if (!f.isFile()) {
            res.error(404, "not found");
            return;
        }
        String key = f.getAbsolutePath() + "|" + f.length() + "|" + f.lastModified();
        String sha;
        synchronized (hashes) {
            sha = hashes.get(key);
        }
        if (sha == null) {
            sha = sha256Of(f);
            synchronized (hashes) {
                hashes.clear();
                hashes.put(key, sha);
            }
        }
        JSONObject o = new JSONObject();
        put(o, "path", f.getAbsolutePath());
        put(o, "size", f.length());
        put(o, "sha256", sha);
        res.json(200, o.toString());
    }

    private static String sha256Of(File f) throws IOException {
        try (java.io.InputStream in = new java.io.FileInputStream(f)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("sha-256 unavailable");
        }
    }

    private void thumb(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File f = resolve(req.param("path"));
        int size = 320;
        try {
            if (req.param("s") != null) size = Math.max(64, Math.min(1024, Integer.parseInt(req.param("s"))));
        } catch (NumberFormatException ignored) { }
        String key = f.getPath() + "|" + f.lastModified() + "|" + size;
        byte[] data = thumbs.get(key);
        if (data == null) {
            Bitmap bmp = null;
            String m = mime(f.getName());
            try {
                if (m.startsWith("video/")) {
                    bmp = ThumbnailUtils.createVideoThumbnail(f.getPath(), MediaStore.Images.Thumbnails.MINI_KIND);
                } else if (m.startsWith("image/")) {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(f.getPath(), o);
                    int sample = 1;
                    while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= size) sample *= 2;
                    o = new BitmapFactory.Options();
                    o.inSampleSize = sample;
                    bmp = BitmapFactory.decodeFile(f.getPath(), o);
                }
            } catch (Throwable ignored) { }
            if (bmp == null) {
                res.error(404, "no thumbnail");
                return;
            }
            float scale = Math.min(1f, (float) size / Math.max(bmp.getWidth(), bmp.getHeight()));
            if (scale < 1f) {
                Bitmap s = Bitmap.createScaledBitmap(bmp, Math.round(bmp.getWidth() * scale), Math.round(bmp.getHeight() * scale), true);
                if (s != bmp) bmp.recycle();
                bmp = s;
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 78, bo);
            bmp.recycle();
            data = bo.toByteArray();
            thumbs.put(key, data);
        }
        res.header("Cache-Control", "private, max-age=86400");
        res.bytes(200, "image/jpeg", data);
    }

    private void zip(HttpServer.Request req, HttpServer.Response res) throws IOException {
        List<File> items = new ArrayList<>();
        for (String p : req.params("p")) items.add(resolve(p));
        if (items.isEmpty()) {
            res.error(400, "nothing selected");
            return;
        }
        String name = items.size() == 1 ? items.get(0).getName() : "NexShare";
        res.header("Content-Disposition", "attachment; filename*=UTF-8''" + URLEncoder.encode(name + ".zip", "UTF-8").replace("+", "%20"));
        TransferTracker.onTransferStart();
        try {
            OutputStream out = res.begin(200, "application/zip", -1);
            ZipOutputStream z = new ZipOutputStream(new java.io.BufferedOutputStream(out, 65536));
            z.setLevel(Deflater.BEST_SPEED);
            for (File f : items) addZip(z, f, f.getName());
            z.finish();
            z.flush();
        } finally {
            TransferTracker.onTransferEnd();
        }
    }

    private void addZip(ZipOutputStream z, File f, String name) throws IOException {
        if (f.isDirectory()) {
            z.putNextEntry(new ZipEntry(name + "/"));
            z.closeEntry();
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) addZip(z, k, name + "/" + k.getName());
            return;
        }
        ZipEntry e = new ZipEntry(name);
        e.setTime(f.lastModified());
        z.putNextEntry(e);
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) z.write(buf, 0, n);
        } catch (IOException ignored) { }
        z.closeEntry();
    }

    private void upload(HttpServer.Request req, HttpServer.Response res) throws IOException {
        if (!"POST".equals(req.method) && !"PUT".equals(req.method)) {
            res.error(400, "use POST");
            return;
        }
        File dir = resolve(req.param("path"));
        String name = cleanName(req.param("name"));
        String rel = req.param("rel"); // optional sub-folder path for folder uploads
        if (rel != null && !rel.isEmpty()) {
            for (String part : rel.split("/")) {
                if (part.isEmpty() || part.equals(".") || part.equals("..")) continue;
                dir = new File(dir, cleanName(part));
            }
            dir = resolve(dir.getPath());
            if (!dir.isDirectory() && !dir.mkdirs()) {
                res.error(500, "cannot create folder");
                return;
            }
        }
        if (name == null || !dir.isDirectory()) {
            res.error(400, "bad target");
            return;
        }
        File target = uniqueFile(dir, name);
        File tmp = new File(dir, "." + target.getName() + ".nexpart");
        boolean ok = false;
        TransferTracker.onTransferStart();
        try {
            try (OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = req.body.read(buf)) > 0) out.write(buf, 0, n);
                ok = req.body.remaining() == 0;
            } finally {
                if (!ok) tmp.delete();
            }
        } finally {
            TransferTracker.onTransferEnd();
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            res.error(500, "cannot save");
            return;
        }
        String lm = req.param("mtime");
        if (lm != null) try {
            target.setLastModified(Long.parseLong(lm));
        } catch (NumberFormatException ignored) { }
        res.json(200, entry(target).toString());
    }

    private void mkdir(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File dir = resolve(req.param("path"));
        String name = cleanName(req.param("name"));
        if (name == null) {
            res.error(400, "bad name");
            return;
        }
        File nd = new File(dir, name);
        if (nd.exists()) {
            res.error(409, "exists");
            return;
        }
        if (!nd.mkdirs() && (!RootIo.isAvailable() || !RootIo.mkdir(nd))) {
            res.error(500, "cannot create");
            return;
        }
        res.json(200, entry(nd).toString());
    }

    private void rename(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File f = resolve(req.param("path"));
        String name = cleanName(req.param("name"));
        if (name == null || isRoot(f)) {
            res.error(400, "bad name");
            return;
        }
        File nf = new File(f.getParentFile(), name);
        if (nf.exists()) {
            res.error(409, "exists");
            return;
        }
        if (!f.renameTo(nf) && (!RootIo.isAvailable() || !RootIo.move(f, nf))) {
            res.error(500, "cannot rename");
            return;
        }
        res.json(200, entry(nf).toString());
    }

    private void delete(HttpServer.Request req, HttpServer.Response res) throws IOException {
        int n = 0;
        for (String p : req.params("p")) {
            File f = resolve(p);
            if (isRoot(f)) continue;
            if (deleteRec(f)) n++;
        }
        res.json(200, "{\"deleted\":" + n + "}");
    }

    private boolean deleteRec(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        boolean ok = f.delete();
        if (!ok && RootIo.isAvailable()) ok = RootIo.delete(f);
        return ok;
    }

    private void copyMove(HttpServer.Request req, HttpServer.Response res, boolean move) throws IOException {
        File dst = resolve(req.param("dst"));
        if (!dst.isDirectory()) {
            res.error(400, "bad destination");
            return;
        }
        int n = 0;
        for (String p : req.params("p")) {
            File src = resolve(p);
            if (isRoot(src)) continue;
            if (dst.getPath().equals(src.getPath()) || dst.getPath().startsWith(src.getPath() + "/")) continue;
            File target = uniqueFile(dst, src.getName());
            boolean ok = move && src.renameTo(target);
            if (!ok) {
                ok = copyRec(src, target);
                if (ok && move) deleteRec(src);
            }
            if (ok) n++;
        }
        res.json(200, "{\"done\":" + n + "}");
    }

    private boolean copyRec(File src, File dst) {
        if (src.isDirectory()) {
            if (!dst.mkdirs()) return false;
            File[] kids = src.listFiles();
            boolean ok = true;
            if (kids != null) for (File k : kids) ok &= copyRec(k, new File(dst, k.getName()));
            return ok;
        }
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            dst.setLastModified(src.lastModified());
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static String cleanName(String n) {
        if (n == null) return null;
        n = n.replace("/", "_").replace("\\", "_").replace("\0", "").trim();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) return null;
        return n;
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; ; i++) {
            f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
    }

    /** Sets the phone wallpaper from either a stored file (?path=) or a POSTed image body. */
    private void setWallpaper(HttpServer.Request req, HttpServer.Response res) throws IOException {
        android.graphics.Bitmap bmp;
        if (req.param("path") != null) {
            File f = resolve(req.param("path"));
            if (!f.isFile()) { res.error(404, "not found"); return; }
            bmp = android.graphics.BitmapFactory.decodeFile(f.getPath());
        } else {
            if (req.contentLength <= 0 || req.contentLength > 64 * 1024 * 1024) { res.error(400, "no image"); return; }
            byte[] data = new byte[(int) req.contentLength];
            int off = 0, n;
            while (off < data.length && (n = req.body.read(data, off, data.length - off)) > 0) off += n;
            bmp = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length);
        }
        if (bmp == null) { res.error(400, "not an image"); return; }
        try {
            android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(ctx);
            String which = req.param("which");
            if (Build.VERSION.SDK_INT >= 24 && "lock".equals(which)) wm.setBitmap(bmp, null, true, android.app.WallpaperManager.FLAG_LOCK);
            else if (Build.VERSION.SDK_INT >= 24 && "home".equals(which)) wm.setBitmap(bmp, null, true, android.app.WallpaperManager.FLAG_SYSTEM);
            else wm.setBitmap(bmp);
            bmp.recycle();
            res.json(200, "{\"ok\":true}");
        } catch (Exception e) {
            res.error(500, e.getMessage());
        }
    }

    // ---------- cloudflare tunnel ----------

    private void tunnelStatus(HttpServer.Response res) throws IOException {
        TunnelManager tm = TunnelManager.get(ctx);
        JSONObject o = new JSONObject();
        put(o, "supported", tm.supported());
        put(o, "state", tm.state().name().toLowerCase(Locale.ROOT));
        put(o, "url", tm.url());
        put(o, "error", tm.error());
        put(o, "mode", Settings.tunnelMode(ctx));
        put(o, "hasToken", !Settings.tunnelToken(ctx).isEmpty());
        put(o, "host", Settings.tunnelHost(ctx));
        put(o, "explain", tm.explain());
        put(o, "attempt", tm.attempt());
        put(o, "log", tm.logTail());
        res.json(200, o.toString());
    }

    private void tunnelStart(HttpServer.Request req, HttpServer.Response res) throws IOException {
        JSONObject b;
        try {
            b = new JSONObject(req.bodyString(1 << 16));
        } catch (Exception e) {
            res.error(400, "bad request");
            return;
        }
        String mode = b.optString("mode", "quick");
        String token = b.optString("token", Settings.tunnelToken(ctx));
        String host = b.has("host") ? b.optString("host", "") : Settings.tunnelHost(ctx);
        // Exposing the files to the internet without a PIN would be reckless: turn it on.
        Settings.requireLogin(ctx);
        try {
            TunnelManager.get(ctx).start(mode, token, host);
        } catch (IllegalArgumentException e) {
            res.error(400, e.getMessage());
            return;
        } catch (Exception e) {
            res.error(500, e.getMessage());
            return;
        }
        tunnelStatus(res);
    }

    /** Tests a Cloudflare tunnel token without starting the tunnel permanently. */
    private void tunnelTestToken(HttpServer.Request req, HttpServer.Response res) throws IOException {
        if (!"POST".equals(req.method)) {
            res.error(405, "method not allowed");
            return;
        }
        JSONObject body;
        try {
            body = new JSONObject(req.bodyString(4096));
        } catch (Exception e) {
            res.error(400, "bad request");
            return;
        }
        String token = body.optString("token", "").trim();
        if (token.isEmpty()) {
            res.error(400, "token vazio");
            return;
        }
        JSONObject result = TunnelManager.get(ctx).testToken(token);
        res.header("Access-Control-Allow-Origin", "*");
        res.json(200, result.toString());
    }

    // ---------- webdav ----------

    private void serveCert(HttpServer.Response res) throws IOException {
        byte[] data = TlsIdentity.certificatePem(ctx);
        res.header("Cache-Control", "no-store");
        res.header("Content-Disposition", "attachment; filename=\"nexshare-ca.crt\"");
        res.bytes(200, "application/x-x509-ca-cert", data);
    }

    private void serveWebdavReg(HttpServer.Response res) throws IOException {
        String reg = "Windows Registry Editor Version 5.00\r\n\r\n"
            + "; Configuração WebDAV para o cliente nativo do Windows (WebClient)\r\n"
            + "; Permite autenticação HTTP Basic sem SSL/HTTPS e eleva limite para 4GB\r\n\r\n"
            + "[HKEY_LOCAL_MACHINE\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters]\r\n"
            + "\"BasicAuthLevel\"=dword:00000002\r\n"
            + "\"FileSizeLimitInBytes\"=dword:ffffffff\r\n";
        byte[] data = reg.getBytes(StandardCharsets.UTF_8);
        res.header("Content-Disposition", "attachment; filename=\"windows-webdav.reg\"");
        res.bytes(200, "application/octet-stream", data);
    }

    /** Public base URL when the Cloudflare tunnel is up ("" when only reachable on the LAN). */
    private String tunnelPublicUrl() {
        TunnelManager tm = TunnelManager.get(ctx);
        String u = tm.url();
        return (tm.state() == TunnelManager.State.CONNECTED && u != null && !u.isEmpty()) ? u : "";
    }

    private String lanHost() {
        Inet4Address ip = MdnsResponder.lanAddress();
        return ip != null ? ip.getHostAddress() : MdnsResponder.HOST;
    }

    /** WebDAV endpoint: the public HTTPS one wins when a tunnel is up (works on locked-down networks). */
    private String davUrl(boolean https) {
        String pub = tunnelPublicUrl();
        if (!pub.isEmpty()) return pub + "/dav/";
        return (https ? "https://" + lanHost() + ":" + ServerService.HTTPS_PORT
                      : "http://" + lanHost() + ":" + ServerService.PORT) + "/dav/";
    }

    private void webdavStatus(HttpServer.Response res) throws IOException {
        Inet4Address ip = MdnsResponder.lanAddress();
        String ipStr = ip != null ? ip.getHostAddress() : "";
        String url = ip != null ? "http://" + ipStr + ":" + ServerService.PORT + "/dav/" : "http://" + MdnsResponder.HOST + ":" + ServerService.PORT + "/dav/";
        String httpsUrl = ip != null ? "https://" + ipStr + ":" + ServerService.HTTPS_PORT + "/dav/" : "https://" + MdnsResponder.HOST + ":" + ServerService.HTTPS_PORT + "/dav/";
        String pub = tunnelPublicUrl();
        JSONObject o = new JSONObject();
        put(o, "enabled", Settings.webdavEnabled(ctx));
        put(o, "url", url);
        put(o, "httpsUrl", httpsUrl);
        put(o, "publicUrl", pub.isEmpty() ? JSONObject.NULL : pub + "/dav/");
        put(o, "user", Settings.authMode(ctx).equals("password") ? Settings.username(ctx) : "nexshare");
        put(o, "pin", Settings.pin(ctx));
        res.json(200, o.toString());
    }

    private void webdavHealth(HttpServer.Response res) throws IOException {
        JSONObject o = webDavHandler.getHealthStatus();
        // Add network info
        Inet4Address ip = MdnsResponder.lanAddress();
        if (ip != null) {
            put(o, "lanIp", ip.getHostAddress());
            put(o, "lanUrl", "http://" + ip.getHostAddress() + ":" + ServerService.PORT + "/dav/");
            put(o, "lanHttpsUrl", "https://" + ip.getHostAddress() + ":" + ServerService.HTTPS_PORT + "/dav/");
        }
        put(o, "mdnsHost", MdnsResponder.HOST + ".local");
        String pub = tunnelPublicUrl();
        if (!pub.isEmpty()) put(o, "tunnelUrl", pub + "/dav/");
        put(o, "authMode", Settings.authMode(ctx));
        put(o, "username", Settings.authMode(ctx).equals("password") ? Settings.username(ctx) : "nexshare");
        put(o, "pin", Settings.authMode(ctx).equals("password") ? "(sua senha)" : Settings.pin(ctx));
        // Windows registry hint
        put(o, "windowsRegistryUrl", "https://" + (ip != null ? ip.getHostAddress() : MdnsResponder.HOST) + ":" + ServerService.HTTPS_PORT + "/api/webdav/reg");
        res.json(200, o.toString());
    }

    private void webdavToggle(HttpServer.Request req, HttpServer.Response res) throws IOException {
        JSONObject body;
        try {
            body = new JSONObject(req.bodyString(1024));
        } catch (Exception e) {
            body = new JSONObject();
        }
        boolean enable = body.optBoolean("enabled", !Settings.webdavEnabled(ctx));
        if (enable) Settings.requireLogin(ctx);
        Settings.setWebdavEnabled(ctx, enable);
        webdavStatus(res);
    }

    // ---------- download station ----------

    private void dlList(HttpServer.Request req, HttpServer.Response res) throws IOException {
        DownloadManager dm = DownloadManager.get(ctx);
        JSONObject o = new JSONObject();
        // Torrent Player sessions are visible only to the player (ephemeral=1). The regular
        // Downloader never lists them, so closing the session leaves no task history behind.
        boolean wantEphemeral = "1".equals(req.param("ephemeral"));
        // Keep the task currently open in the player even when it was reused from the normal
        // Downloader (same info-hash) and therefore is not ephemeral. Without this, one poll
        // could hide the session and the next request would answer "task not found".
        String keepId = req.param("id");
        JSONArray visible = new JSONArray();
        JSONArray all = dm.list();
        for (int i = 0; i < all.length(); i++) {
            JSONObject t = all.optJSONObject(i);
            if (t == null) continue;
            if (t.optBoolean("ephemeral") == wantEphemeral
                || (keepId != null && keepId.equals(t.optString("id")))) visible.put(t);
        }
        put(o, "tasks", visible);
        put(o, "defaultDir", DownloadManager.defaultDir().getAbsolutePath());
        put(o, "torrent", dm.torrentSupported());
        res.json(200, o.toString());
    }

    private File dlDir(String p) throws IOException {
        if (p == null || p.isEmpty()) return DownloadManager.defaultDir();
        return resolve(p);
    }

    private void dlAdd(HttpServer.Request req, HttpServer.Response res) throws IOException {
        JSONObject body;
        try {
            body = new JSONObject(req.bodyString(1 << 20));
        } catch (Exception e) {
            res.error(400, "bad request");
            return;
        }
        File dir = dlDir(body.optString("dest", null));
        String urls = body.optString("urls", "");
        boolean hold = body.optBoolean("paused", false);
        // Torrent Player sessions are temporary: isolated folder, never saved in history.
        boolean ephemeral = body.optBoolean("ephemeral", false);
        int added = 0;
        StringBuilder errors = new StringBuilder();
        JSONArray ids = new JSONArray();
        JSONArray ephemerals = new JSONArray();
        for (String line : urls.split("\\s*\\n\\s*")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            try {
                DownloadManager.Task t = DownloadManager.get(ctx).addUrl(line, dir, ephemeral);
                boolean reuseNormal = t.reused && !t.ephemeral;
                t.reused = false;
                if (hold && "torrent".equals(t.type) && !reuseNormal) {
                    // Keep the torrent in metadata-only mode so the workspace can show the
                    // file list before anything is actually downloaded. A torrent borrowed
                    // from the normal Downloader must not be paused here.
                    t.awaitingSelection = true;
                    t.status = "metadata";
                    DownloadManager.get(ctx).save();
                }
                ids.put(t.id);
                ephemerals.put(t.ephemeral);
                added++;
            } catch (IOException e) {
                errors.append(e.getMessage()).append('\n');
            }
        }
        if (added == 0) {
            res.error(400, errors.length() > 0 ? errors.toString().trim() : "no links");
            return;
        }
        res.json(200, "{\"added\":" + added + ",\"ids\":" + ids + ",\"ephemeral\":" + ephemerals + "}");
    }

    private void dlTorrent(HttpServer.Request req, HttpServer.Response res) throws IOException {
        if (req.contentLength <= 0 || req.contentLength > 20 * 1024 * 1024) {
            res.error(400, "bad torrent file");
            return;
        }
        byte[] data = new byte[(int) req.contentLength];
        int off = 0, n;
        while (off < data.length && (n = req.body.read(data, off, data.length - off)) > 0) off += n;
        DownloadManager.Task t;
        boolean ephemeral = isOn(req, null, "ephemeral");
        try {
            t = DownloadManager.get(ctx).addTorrent(null, data, dlDir(req.param("dest")), ephemeral);
        } catch (IOException e) {
            res.error(400, e.getMessage());
            return;
        }
        boolean reuseNormal = t.reused && !t.ephemeral;
        t.reused = false;
        if (isOn(req, null, "paused") && !reuseNormal) {
            // Stay metadata-only, but do NOT pause the handle: a paused magnet never
            // receives metadata and the file picker would stay empty forever.
            t.awaitingSelection = true;
            t.status = "metadata";
            DownloadManager.get(ctx).save();
            TorrentEngine te = DownloadManager.get(ctx).torrentEngine();
            if (te != null) te.prepareMetadata(t);
        }
        res.json(200, "{\"added\":1,\"ids\":[" + JSONObject.quote(t.id)
            + "],\"ephemeral\":[" + t.ephemeral + "]}");
    }

    /**
     * Direct PC download: confirms the chosen torrent file, prioritises its pieces and
     * redirects the PC browser to the attachment stream. The PC downloads while the phone
     * feeds pieces; it does not need to wait for the whole torrent. No payload starts until
     * this link is opened (or the Torrent Player's play button is pressed).
     */
    private void dlPc(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String id = req.param("id");
        DownloadManager dm = DownloadManager.get(ctx);
        DownloadManager.Task t = dm.getTask(id);
        if (t == null) {
            res.error(404, "tarefa não encontrada");
            return;
        }
        if ("http".equals(t.type)) {
            if (t.url == null || t.url.isEmpty()) {
                res.error(404, "link não encontrado");
                return;
            }
            res.header("Location", t.url);
            res.text(302, "text/plain", "Baixando no PC: " + t.url);
            return;
        }
        if (!"torrent".equals(t.type)) {
            res.error(400, "tarefa não é um torrent");
            return;
        }
        TorrentEngine te = dm.torrentEngine();
        if (te == null) {
            res.error(503, "motor de torrent indisponível");
            return;
        }
        List<JSONObject> files = te.listFiles(t);
        if (files.isEmpty()) {
            res.error(503, "metadados ainda não chegaram; tente de novo em alguns segundos");
            return;
        }
        int idx = -1;
        try { idx = Integer.parseInt(req.param("index")); } catch (Exception ignored) { }
        if (idx < 0 || idx >= files.size()) idx = te.pickBestFile(t);
        if (idx < 0 || idx >= files.size()) {
            // A selection may exclude every file; for a direct PC download the chosen video
            // is still valid and prioritizeFile(confirm) will add it to the selection.
            long best = -1;
            for (int i = 0; i < files.size(); i++) {
                String name = files.get(i).optString("name", "");
                if (!TorrentEngine.isVideo(name)) continue;
                long size = files.get(i).optLong("size", 0);
                if (size > best) { best = size; idx = i; }
            }
            if (idx < 0) {
                // A torrent does not need a video to be sent to the PC (ZIP, ISO, etc.).
                for (int i = 0; i < files.size(); i++) {
                    long size = files.get(i).optLong("size", 0);
                    if (size > best) { best = size; idx = i; }
                }
            }
        }
        if (idx < 0 || idx >= files.size()) {
            res.error(404, "nenhum arquivo disponível");
            return;
        }
        JSONObject fi = files.get(idx);
        String path = fi.optString("fullPath", "");
        if (path.isEmpty()) {
            res.error(404, "arquivo não encontrado");
            return;
        }
        // Opening the PC link is an explicit confirmation to download this file.
        te.prioritizeFile(t, idx, true);
        dm.resume(t.id);
        dm.save();
        String url = "/api/file?path=" + encodeQuery(path)
            + "&token=" + getOrCreateStreamToken() + "&attach=1";
        res.header("Location", url);
        res.text(302, "text/plain", "Baixando no PC: " + fi.optString("name", "arquivo"));
    }

    /** Converts HEIC/HEIF/TIFF to JPEG so every browser can display it. */
    private void image(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File f;
        try {
            f = resolve(req.param("path"));
        } catch (SecurityException e) {
            res.error(403, "fora do armazenamento");
            return;
        }
        if (!f.isFile()) {
            res.error(404, "imagem não encontrada");
            return;
        }
        Bitmap bmp;
        try {
            bmp = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (bmp == null) throw new IOException("formato de imagem não suportado");
            int max = 4096;
            if (Math.max(bmp.getWidth(), bmp.getHeight()) > max) {
                float scale = max / (float) Math.max(bmp.getWidth(), bmp.getHeight());
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, Math.round(bmp.getWidth() * scale), Math.round(bmp.getHeight() * scale), true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 92, out);
            bmp.recycle();
            byte[] data = out.toByteArray();
            res.header("Cache-Control", "private, max-age=86400");
            OutputStream os = res.begin(200, "image/jpeg", data.length);
            os.write(data);
        } catch (Exception e) {
            res.error(415, "não foi possível converter esta imagem: " + e.getMessage());
        }
    }

    // ---------- browser compatibility (remux) ----------

    private void remuxStart(HttpServer.Request req, HttpServer.Response res) throws IOException {
        JSONObject body;
        try {
            body = new JSONObject(req.bodyString(65536));
        } catch (Exception e) {
            res.error(400, "bad request");
            return;
        }
        File src;
        try {
            src = resolvePlayer(body.optString("path", ""));
        } catch (SecurityException e) {
            res.error(403, "fora do armazenamento");
            return;
        }
        if (!src.isFile()) {
            res.error(404, "arquivo não encontrado");
            return;
        }
        try {
            MediaRemux.Job job = MediaRemux.start(ctx, src);
            res.json(200, job.toJson().toString());
        } catch (Exception e) {
            res.error(400, e.getMessage());
        }
    }

    private void remuxStatus(HttpServer.Request req, HttpServer.Response res) throws IOException {
        MediaRemux.Job job = MediaRemux.get(req.param("id"));
        if (job == null) {
            res.error(404, "conversão não encontrada");
            return;
        }
        res.json(200, job.toJson().toString());
    }

    private void remuxFile(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File f = MediaRemux.file(req.param("id"));
        if (f == null || !f.isFile()) {
            res.error(404, "vídeo ainda não convertido");
            return;
        }
        long len = f.length();
        long start = 0, end = len - 1;
        boolean partial = false;
        String range = req.header("range");
        if (range != null && range.startsWith("bytes=") && !range.contains(",")) {
            String[] rr = range.substring(6).split("-", -1);
            try {
                if (rr[0].isEmpty()) start = Math.max(0, len - Long.parseLong(rr[1]));
                else {
                    start = Long.parseLong(rr[0]);
                    if (!rr[1].isEmpty()) end = Math.min(Long.parseLong(rr[1]), len - 1);
                }
                partial = true;
            } catch (NumberFormatException ignored) { }
            if (start >= len || start > end) {
                res.header("Content-Range", "bytes */" + len);
                res.begin(416, null, 0);
                return;
            }
        }
        res.header("Accept-Ranges", "bytes");
        res.header("Content-Disposition", "inline");
        if (partial) res.header("Content-Range", "bytes " + start + "-" + end + "/" + len);
        long count = len == 0 ? 0 : end - start + 1;
        OutputStream out = res.begin(partial ? 206 : 200, "video/mp4", count);
        if (len == 0) return;
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start);
            byte[] buf = new byte[65536];
            long left = count;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
        }
    }

    private static boolean isTailscale(String host) {
        // Tailscale uses CGNAT 100.64.0.0/10.
        try {
            String[] p = host.split("\\.");
            if (p.length != 4) return false;
            int a = Integer.parseInt(p[0]), b = Integer.parseInt(p[1]);
            return a == 100 && b >= 64 && b <= 127;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isGlobalV6(String host) {
        return host != null && !host.isEmpty()
            && !host.startsWith("fe80") && !host.startsWith("fc") && !host.startsWith("fd")
            && !host.equals("::1");
    }

    // ---------- ZIP archives ----------

    private void archiveList(HttpServer.Request req, HttpServer.Response res) throws IOException {
        File f;
        try {
            f = resolve(req.param("path"));
        } catch (SecurityException e) {
            res.error(403, "fora do armazenamento");
            return;
        }
        if (!f.isFile() || !ArchiveManager.isArchive(f.getName())) {
            res.error(400, "não é um arquivo ZIP");
            return;
        }
        try {
            JSONArray entries = ArchiveManager.list(f);
            JSONObject o = new JSONObject();
            put(o, "path", f.getAbsolutePath());
            put(o, "name", f.getName());
            put(o, "count", entries.length());
            put(o, "entries", entries);
            res.json(200, o.toString());
        } catch (Exception e) {
            res.error(400, "ZIP inválido ou protegido: " + e.getMessage());
        }
    }

    /** Finds ZIP files inside a torrent's destination folder (or any folder). */
    private void archiveFind(HttpServer.Request req, HttpServer.Response res) throws IOException {
        JSONArray out = new JSONArray();
        String taskId = req.param("task");
        if (taskId != null && !taskId.isEmpty()) {
            DownloadManager.Task t = DownloadManager.get(ctx).getTask(taskId);
            if (t == null) {
                res.error(404, "tarefa não encontrada");
                return;
            }
            TorrentEngine te = DownloadManager.get(ctx).torrentEngine();
            if (te != null) {
                for (JSONObject fi : te.listFiles(t)) {
                    String full = fi.optString("fullPath", "");
                    if (!full.isEmpty() && ArchiveManager.isArchive(full)) {
                        File f = new File(full);
                        if (f.isFile()) out.put(entry(f));
                    }
                }
            }
            File direct = new File(t.dest, t.name == null ? "" : t.name);
            if (direct.isFile() && ArchiveManager.isArchive(direct.getName())) out.put(entry(direct));
            if (out.length() == 0) findArchives(new File(t.dest), out, 0);
        } else {
            File dir;
            try {
                dir = resolve(req.param("path"));
            } catch (SecurityException e) {
                res.error(403, "fora do armazenamento");
                return;
            }
            findArchives(dir, out, 0);
        }
        JSONObject o = new JSONObject();
        put(o, "entries", out);
        res.json(200, o.toString());
    }

    private void findArchives(File dir, JSONArray out, int depth) {
        if (dir == null || depth > 5 || out.length() >= 100) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (out.length() >= 100) return;
            if (f.isDirectory()) {
                if (!f.getName().equals("Android")) findArchives(f, out, depth + 1);
            } else if (ArchiveManager.isArchive(f.getName())) {
                out.put(entry(f));
            }
        }
    }

    private void archiveExtract(HttpServer.Request req, HttpServer.Response res) throws IOException {
        JSONObject body;
        try {
            body = new JSONObject(req.bodyString(1 << 20));
        } catch (Exception e) {
            res.error(400, "bad request");
            return;
        }
        File zip, dest;
        try {
            zip = resolve(body.optString("path", ""));
            dest = body.optString("dest", "").isEmpty()
                ? zip.getParentFile()
                : resolve(body.optString("dest"));
        } catch (SecurityException e) {
            res.error(403, "fora do armazenamento");
            return;
        }
        List<String> entries = new ArrayList<>();
        JSONArray arr = body.optJSONArray("entries");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) entries.add(arr.optString(i));
        }
        try {
            ArchiveManager.Job job = ArchiveManager.start(zip, dest, entries);
            JSONObject o = job.toJson();
            put(o, "ok", true);
            res.json(200, o.toString());
        } catch (Exception e) {
            res.error(400, e.getMessage());
        }
    }

    private void archiveStatus(HttpServer.Request req, HttpServer.Response res) throws IOException {
        ArchiveManager.Job job = ArchiveManager.get(req.param("id"));
        if (job == null) {
            res.error(404, "extração não encontrada");
            return;
        }
        res.json(200, job.toJson().toString());
    }

    // ---------- system ----------

    private void system(HttpServer.Response res) throws IOException {
        JSONObject o = new JSONObject();
        put(o, "name", Settings.serverName(ctx));
        put(o, "backgroundRun", Settings.backgroundRunEnabled(ctx));
        put(o, "bootStart", Settings.bootStartEnabled(ctx));
        put(o, "model", Build.MANUFACTURER + " " + Build.MODEL);
        put(o, "android", Build.VERSION.RELEASE);
        put(o, "sdk", Build.VERSION.SDK_INT);
        put(o, "uptime", SystemClock.elapsedRealtime());
        put(o, "cores", Runtime.getRuntime().availableProcessors());
        Inet4Address ip = MdnsResponder.lanAddress();
        put(o, "ip", ip == null ? "" : ip.getHostAddress());
        put(o, "host", MdnsResponder.HOST);
        JSONArray urls = new JSONArray();
        String ipv6 = "";
        try {
            java.util.Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a == null || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress()) continue;
                    String host = a.getHostAddress();
                    if (host == null) continue;
                    int pct = host.indexOf('%');
                    if (pct > 0) host = host.substring(0, pct);
                    boolean v6 = a instanceof Inet6Address;
                    String url;
                    if (v6) {
                        if (!isGlobalV6(host)) continue;
                        url = "http://[" + host + "]:" + ServerService.PORT;
                        if (ipv6.isEmpty()) ipv6 = host;
                    } else {
                        if (host.startsWith("169.254.")) continue;
                        url = "http://" + host + ":" + ServerService.PORT;
                    }
                    JSONObject u = new JSONObject();
                    put(u, "kind", v6 ? "ipv6" : (isTailscale(host) ? "tailscale" : "lan"));
                    put(u, "label", v6 ? "IPv6 direto" : (isTailscale(host) ? "Tailscale" : "Rede local"));
                    put(u, "url", url);
                    put(u, "host", host);
                    urls.put(u);
                }
            }
        } catch (Exception ignored) { }
        put(o, "ipv6", ipv6);
        put(o, "urls", urls);
        put(o, "port", ServerService.PORT);
        put(o, "httpsPort", ServerService.HTTPS_PORT);
        put(o, "httpsEnabled", serverRef.length > 1 && serverRef[1] != null);
        int conns = 0;
        for (HttpServer s : serverRef) {
            if (s != null) conns += s.activeConnections.get();
        }
        put(o, "connections", conns);

        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        put(o, "memTotal", mi.totalMem);
        put(o, "memAvail", mi.availMem);

        put(o, "cpu", cpuPercent());

        StatFs st = new StatFs(Environment.getExternalStorageDirectory().getPath());
        put(o, "diskTotal", st.getTotalBytes());
        put(o, "diskFree", st.getAvailableBytes());

        double batTemp = -1;
        Intent bat = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (bat != null) {
            int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            put(o, "battery", level < 0 ? -1 : Math.round(level * 100f / scale));
            put(o, "charging", bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0);
            batTemp = bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0;
            put(o, "batteryTemp", batTemp);
        }

        double cpuTemp = readCpuTemp();
        if (cpuTemp > 0) {
            put(o, "cpuTemp", cpuTemp);
            put(o, "temp", cpuTemp);
        } else if (batTemp > 0) {
            put(o, "temp", batTemp);
        }

        put(o, "eco", ServerService.isEcoMode());
        put(o, "rx", TrafficStats.getTotalRxBytes());
        put(o, "tx", TrafficStats.getTotalTxBytes());

        // Usage panel: is anything actually happening right now?
        put(o, "transfers", TransferTracker.getActiveCount());
        put(o, "lastTransfer", TransferTracker.getLastTransferEndTime());
        DownloadManager dm0 = DownloadManager.get(ctx);
        long tDown = 0, tUp = 0;
        int activeTorrents = 0, streaming = 0;
        JSONArray tlist = new JSONArray();
        for (DownloadManager.Task task : dm0.getTorrentTasks()) {
            if (task.speed > 0) activeTorrents++;
            if (task.upSpeed > 0) tUp += task.upSpeed;
            if (task.speed > 0) tDown += task.speed;
            if (task.priorityFile >= 0 && ("downloading".equals(task.status) || "seeding".equals(task.status))) streaming++;
            boolean working = "downloading".equals(task.status) || "metadata".equals(task.status)
                || "checking".equals(task.status) || "seeding".equals(task.status)
                || task.speed > 0 || task.upSpeed > 0;
            if (working && tlist.length() < 6) {
                JSONObject tb = new JSONObject();
                put(tb, "id", task.id);
                put(tb, "name", task.name);
                put(tb, "status", task.status);
                put(tb, "speed", task.speed);
                put(tb, "upSpeed", task.upSpeed);
                put(tb, "done", task.done);
                put(tb, "total", task.total);
                put(tb, "eta", task.etaSeconds());
                put(tb, "addon", task.fromAddon);
                put(tb, "streaming", task.priorityFile >= 0);
                tlist.put(tb);
            }
        }
        put(o, "torrents", tlist);
        put(o, "activeTorrents", activeTorrents);
        put(o, "streaming", streaming);
        put(o, "torrentDown", tDown);
        put(o, "torrentUp", tUp);
        put(o, "webdav", Settings.webdavEnabled(ctx));
        put(o, "tunnel", tunnelPublicUrl());
        put(o, "time", System.currentTimeMillis());
        put(o, "version", Flavor.VERSION);
        put(o, "flavor", Flavor.ROOT ? "root" : "normal");
        res.json(200, o.toString());
    }

    /** Real CPU calculation: /proc/stat if readable or via root; otherwise process-level CPU usage. */
    private synchronized double cpuPercent() {
        // 1. Try reading /proc/stat directly (works on Android <= 7 or permissive SELinux)
        try (RandomAccessFile r = new RandomAccessFile("/proc/stat", "r")) {
            String line = r.readLine();
            if (line != null && line.startsWith("cpu ")) {
                double pct = parseCpuStat(line);
                if (pct >= 0) return pct;
            }
        } catch (Exception ignored) { }

        // 2. In Root edition, read /proc/stat via root shell if granted
        if (Flavor.ROOT && RootShell.available()) {
            try {
                String out = RootShell.main().exec("head -n 1 /proc/stat", 600);
                if (out != null && out.startsWith("cpu ")) {
                    double pct = parseCpuStat(out);
                    if (pct >= 0) return pct;
                }
            } catch (Exception ignored) { }
        }

        // 3. Process-level CPU from android.os.Process.getElapsedCpuTime()
        try {
            long procCpu = android.os.Process.getElapsedCpuTime();
            long now = SystemClock.elapsedRealtime();
            int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
            double pct = -1;
            if (lastProcCpu > 0 && lastProcTime > 0 && now > lastProcTime) {
                long dCpu = procCpu - lastProcCpu;
                long dTime = now - lastProcTime;
                pct = (dCpu * 100.0) / (dTime * cores);
                pct = Math.min(100.0, Math.max(0.0, pct));
            }
            lastProcCpu = procCpu;
            lastProcTime = now;
            if (pct >= 0) return Math.round(pct * 10.0) / 10.0;
        } catch (Exception ignored) { }

        return 0.5;
    }

    private double parseCpuStat(String line) {
        String[] t = line.trim().split("\\s+");
        if (t.length < 5) return -1;
        long idle = Long.parseLong(t[4]) + (t.length > 5 ? Long.parseLong(t[5]) : 0);
        long total = 0;
        for (int i = 1; i < t.length; i++) total += Long.parseLong(t[i]);
        long[] cur = {total, idle};
        double pct = -1;
        if (lastCpu != null && cur[0] > lastCpu[0]) {
            pct = 100.0 * (1 - (double) (cur[1] - lastCpu[1]) / (cur[0] - lastCpu[0]));
        }
        lastCpu = cur;
        return pct >= 0 ? Math.round(pct * 10.0) / 10.0 : -1;
    }

    public static double readCpuTemp() {
        for (int i = 0; i <= 24; i++) {
            File f = new File("/sys/class/thermal/thermal_zone" + i + "/temp");
            if (f.exists() && f.canRead()) {
                try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
                    String line = r.readLine();
                    if (line != null) {
                        double t = Double.parseDouble(line.trim());
                        if (t > 1000) t = t / 1000.0;
                        if (t >= 15.0 && t <= 110.0) {
                            return Math.round(t * 10.0) / 10.0;
                        }
                    }
                } catch (Exception ignored) { }
            }
        }
        return -1;
    }

    private static long readLong(String path) {
        try (RandomAccessFile r = new RandomAccessFile(path, "r")) {
            return Long.parseLong(r.readLine().trim());
        } catch (Exception e) {
            return -1;
        }
    }

    // ---------- helpers ----------

    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) { }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    private static final Map<String, String> MIME = new HashMap<>();

    static {
        String[] m = {
            "html", "text/html; charset=utf-8", "htm", "text/html; charset=utf-8", "css", "text/css; charset=utf-8",
            "js", "application/javascript; charset=utf-8", "json", "application/json", "svg", "image/svg+xml",
            "txt", "text/plain; charset=utf-8", "log", "text/plain; charset=utf-8", "md", "text/plain; charset=utf-8",
            "csv", "text/plain; charset=utf-8", "xml", "text/xml; charset=utf-8", "ico", "image/x-icon",
            "jpg", "image/jpeg", "jpeg", "image/jpeg", "png", "image/png", "gif", "image/gif", "webp", "image/webp",
            "bmp", "image/bmp", "heic", "image/heic", "heif", "image/heif",
            "mp4", "video/mp4", "m4v", "video/mp4", "webm", "video/webm", "mkv", "video/x-matroska", "3gp", "video/3gpp",
            "mov", "video/quicktime", "avi", "video/x-msvideo", "ts", "video/mp2t", "m2ts", "video/mp2t",
            "mpg", "video/mpeg", "mpeg", "video/mpeg", "wmv", "video/x-ms-wmv", "flv", "video/x-flv",
            "vob", "video/dvd", "ogv", "video/ogg", "iso", "application/x-iso9660-image",
            "mp3", "audio/mpeg", "m4a", "audio/mp4", "aac", "audio/aac", "ogg", "audio/ogg", "opus", "audio/ogg",
            "wav", "audio/wav", "flac", "audio/flac", "amr", "audio/amr",
            "pdf", "application/pdf", "zip", "application/zip", "apk", "application/vnd.android.package-archive",
        };
        for (int i = 0; i < m.length; i += 2) MIME.put(m[i], m[i + 1]);
    }

    /** Percent-encodes a value for a query string. URLEncoder emits '+' for spaces, but our
     *  query parser treats '+' as a literal plus, so spaces must go as %20. */
    static String encodeQuery(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return value;
        }
    }

    private static long parseLong(String s, long fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return fallback; }
    }

    static String mime(String name) {
        int dot = name.lastIndexOf('.');
        String t = dot >= 0 ? MIME.get(name.substring(dot + 1).toLowerCase(Locale.ROOT)) : null;
        return t == null ? "application/octet-stream" : t;
    }

    private void checkUpdate(HttpServer.Response res) throws IOException {
        try {
            // This must stay synchronous. The HTTP server writes the response after
            // handle() returns; doing the network lookup on a detached thread let the
            // server send its own 404/close first, and the browser reported
            // "Failed to fetch" instead of showing the update result.
            // Use GitHub release pages instead of api.github.com: the
            // unauthenticated API is limited to 60 requests/hour and returns
            // 403 when that quota is exhausted.
            GitHubRelease.Release rel = GitHubRelease.latest();
            String latestVer = rel.version;
            String currentVer = Flavor.VERSION;
            boolean hasUpdate = AutoUpdater.isNewerVersion(latestVer, currentVer)
                && rel.downloadUrl != null && !rel.downloadUrl.isEmpty();

            JSONObject out = new JSONObject();
            put(out, "ok", true);
            put(out, "currentVersion", currentVer);
            put(out, "latestVersion", latestVer);
            put(out, "hasUpdate", hasUpdate);
            put(out, "title", rel.title);
            put(out, "notes", rel.notes);
            put(out, "releaseUrl", rel.pageUrl);
            put(out, "downloadUrl", rel.downloadUrl);
            put(out, "assetName", rel.assetName);
            put(out, "size", rel.size);
            put(out, "flavor", Flavor.ROOT ? "root" : "normal");
            res.json(200, out.toString());
        } catch (Exception e) {
            res.error(500, "Failed to check update: " + e.getMessage());
        }
    }

    public static class UpdateTask {
        public static volatile String state = "idle"; // idle, waiting_idle, downloading, installing, prompt, done, error
        public static volatile int progress = 0;
        public static volatile long downloaded = 0;
        public static volatile long total = 0;
        public static volatile String message = "";
        public static volatile String error = "";
        public static volatile String version = "";
    }

    private void diag(HttpServer.Response res) throws IOException {
        JSONObject o = new JSONObject();
        put(o, "version", Flavor.VERSION);
        put(o, "model", Build.MANUFACTURER + " " + Build.MODEL);
        put(o, "android", Build.VERSION.RELEASE);
        put(o, "sdk", Build.VERSION.SDK_INT);
        put(o, "abi", Build.SUPPORTED_ABIS);
        put(o, "playerLog", tailFile(new File(ctx.getCacheDir(), "player.log"), 30_000));
        put(o, "crashLog", tailFile(new File(ctx.getFilesDir(), "last-crash.txt"), 30_000));
        JSONArray exits = new JSONArray();
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (Build.VERSION.SDK_INT >= 30 && am != null) {
                List<ApplicationExitInfo> list =
                        am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 12);
                for (ApplicationExitInfo e : list) {
                    JSONObject x = new JSONObject();
                    put(x, "time", new java.util.Date(e.getTimestamp()).toString());
                    put(x, "reason", exitReason(e.getReason()));
                    put(x, "description", e.getDescription());
                    put(x, "importance", e.getImportance());
                    put(x, "status", e.getStatus());
                    exits.put(x);
                }
            }
        } catch (Throwable e) {
            put(o, "exitError", e.toString());
        }
        put(o, "exits", exits);
        if (Flavor.ROOT && RootShell.available()) {
            try {
                String log = RootShell.main().exec(
                        "logcat -b crash -d -t 3000; echo '--- main ---'; logcat -d -t 1500 --pid="
                                + android.os.Process.myPid(), 10000);
                put(o, "rootLog", log.length() > 40_000 ? log.substring(log.length() - 40_000) : log);
            } catch (Throwable e) {
                put(o, "rootLogError", e.toString());
            }
        }
        res.json(200, o.toString());
    }

    private static String exitReason(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_CRASH: return "crash";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "crash_native";
            case ApplicationExitInfo.REASON_ANR: return "anr";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "initialization_failure";
            case ApplicationExitInfo.REASON_SIGNALED: return "signaled";
            case ApplicationExitInfo.REASON_EXIT_SELF: return "exit_self";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "low_memory";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "excessive_resource_usage";
            case ApplicationExitInfo.REASON_FREEZER: return "freezer";
            case ApplicationExitInfo.REASON_OTHER: return "other";
            case ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE: return "package_state_change";
            case ApplicationExitInfo.REASON_PACKAGE_UPDATED: return "package_updated";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "user_requested";
            default: return "reason_" + reason;
        }
    }

    private static String tailFile(File f, int max) {
        if (f == null || !f.isFile()) return "";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long start = Math.max(0, raf.length() - max);
            raf.seek(start);
            byte[] data = new byte[(int) (raf.length() - start)];
            raf.readFully(data);
            return new String(data, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "log error: " + e.getMessage();
        }
    }

    private void updateStatus(HttpServer.Response res) throws IOException {
        JSONObject o = new JSONObject();
        put(o, "ok", true);
        put(o, "state", UpdateTask.state);
        put(o, "progress", UpdateTask.progress);
        put(o, "downloaded", UpdateTask.downloaded);
        put(o, "total", UpdateTask.total);
        put(o, "msg", UpdateTask.message);
        put(o, "error", UpdateTask.error);
        put(o, "version", UpdateTask.version);
        put(o, "flavor", Flavor.ROOT ? "root" : "normal");
        put(o, "autoUpdate", Settings.autoUpdateEnabled(ctx));
        put(o, "activeTransfers", TransferTracker.getActiveCount());
        put(o, "busy", TransferTracker.isBusy(ctx));
        res.json(200, o.toString());
    }

    private void updateAuto(HttpServer.Request req, HttpServer.Response res) throws IOException {
        if ("POST".equals(req.method)) {
            String en = req.param("enabled");
            if (en == null) {
                try {
                    JSONObject b = new JSONObject(req.bodyString(1024));
                    if (b.has("enabled")) en = b.optBoolean("enabled") ? "1" : "0";
                } catch (Exception ignored) { }
            }
            if (en != null) {
                boolean on = "1".equals(en) || "true".equalsIgnoreCase(en);
                Settings.setAutoUpdateEnabled(ctx, on);
                if (on) {
                    AutoUpdater.get(ctx).triggerCheck();
                }
            }
        }
        JSONObject o = new JSONObject();
        put(o, "ok", true);
        put(o, "autoUpdate", Settings.autoUpdateEnabled(ctx));
        put(o, "busy", TransferTracker.isBusy(ctx));
        put(o, "activeTransfers", TransferTracker.getActiveCount());
        res.json(200, o.toString());
    }

    /**
     * Controls whether the server may stay alive outside the app and whether it may start
     * on boot. Disabling the background option also stops the current foreground service,
     * which is what releases the wake locks and stops the phone from being kept awake.
     */
    private void serverLifecycle(HttpServer.Request req, HttpServer.Response res) throws IOException {
        boolean background = Settings.backgroundRunEnabled(ctx);
        boolean boot = Settings.bootStartEnabled(ctx);
        boolean changed = false;
        if ("POST".equals(req.method)) {
            try {
                JSONObject body = new JSONObject(req.bodyString(4096));
                if (body.has("background")) {
                    background = body.optBoolean("background", background);
                    changed = true;
                }
                if (body.has("bootStart")) {
                    boot = body.optBoolean("bootStart", boot);
                    changed = true;
                }
            } catch (Exception ignored) { }
            if (!background) boot = false;
            if (changed) {
                Settings.setBackgroundRunEnabled(ctx, background);
                Settings.setBootStartEnabled(ctx, boot);
            }
        }
        boolean stopping = !background && ServerService.running;
        if (stopping) {
            final Context c = ctx;
            new Thread(() -> {
                try { Thread.sleep(900L); } catch (InterruptedException ignored) { }
                // The user may have re-enabled background sharing in the meantime.
                if (!Settings.backgroundRunEnabled(c)) c.stopService(new Intent(c, ServerService.class));
            }, "nexshare-stop-background").start();
        }
        JSONObject o = new JSONObject();
        put(o, "ok", true);
        put(o, "backgroundRun", background);
        put(o, "bootStart", boot);
        put(o, "stopping", stopping);
        res.json(200, o.toString());
    }

    private void installUpdate(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String downloadUrl = req.param("url");
        String version = req.param("version");
        long expectedSize = parseLong(req.param("size"), 0);
        if (downloadUrl == null || downloadUrl.isEmpty()) {
            try {
                JSONObject b = new JSONObject(req.bodyString(4096));
                downloadUrl = b.optString("url", null);
                if (version == null || version.isEmpty()) version = b.optString("version", "");
                if (expectedSize <= 0) expectedSize = b.optLong("size", 0);
            } catch (Exception ignored) { }
        }
        if (downloadUrl == null || downloadUrl.isEmpty()) {
            res.error(400, "Missing download URL");
            return;
        }

        if ("downloading".equals(UpdateTask.state) || "installing".equals(UpdateTask.state)) {
            res.json(200, "{\"ok\":true,\"status\":\"already_running\",\"msg\":\"Update already in progress\"}");
            return;
        }

        UpdateTask.state = "downloading";
        UpdateTask.progress = 0;
        UpdateTask.downloaded = 0;
        UpdateTask.total = expectedSize > 0 ? expectedSize : 0;
        UpdateTask.version = version == null ? "" : version;
        UpdateTask.message = "Starting download...";
        UpdateTask.error = "";

        // Respond immediately to prevent HTTP timeouts and Failed to fetch!
        res.json(200, "{\"ok\":true,\"status\":\"started\",\"msg\":\"Update download started in background\"}");

        final String targetUrl = downloadUrl;
        new Thread(new Runnable() {
            @Override
            public void run() {
                File apkDir = new File(ctx.getCacheDir(), "apk");
                apkDir.mkdirs();
                File apk = new File(apkDir, "update.apk");

                try {
                    // Do not compete with an active player or transfer. Downloading a
                    // 50 MB APK while ffmpeg is remuxing is exactly when low-memory
                    // devices tend to kill the app.
                    while (TransferTracker.isBusy(ctx) || LiveHls.hasActiveSessions()) {
                        UpdateTask.state = "waiting_idle";
                        UpdateTask.message = "Aguardando transferências e o Torrent Player fecharem para baixar a atualização...";
                        try {
                            Thread.sleep(3000);
                        } catch (InterruptedException ignored) { }
                    }
                    UpdateTask.state = "downloading";
                    UpdateTask.message = "Baixando atualização...";

                    java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(targetUrl).openConnection();
                    conn.setRequestProperty("User-Agent", "NexShare/" + Flavor.VERSION);
                    conn.setInstanceFollowRedirects(true);
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(60000);
                    int code = conn.getResponseCode();
                    if (code >= 400) {
                        UpdateTask.state = "error";
                        UpdateTask.error = "HTTP error " + code + " downloading update";
                        return;
                    }
                    long len = conn.getContentLengthLong();
                    if (len > 0) UpdateTask.total = len;
                    else if (UpdateTask.total <= 0) UpdateTask.total = 48000000;
                    UpdateTask.message = "Downloading update...";

                    try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(apk)) {
                        byte[] buf = new byte[65536];
                        int n;
                        long done = 0;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            done += n;
                            UpdateTask.downloaded = done;
                            if (UpdateTask.total > 0) {
                                UpdateTask.progress = (int) Math.min(99, (done * 100) / UpdateTask.total);
                            }
                        }
                    }

                    if (apk.length() < 1024 * 1024) {
                        throw new IOException("APK inválido ou download incompleto (" + apk.length() + " bytes)");
                    }
                    if (len > 0 && apk.length() != len) {
                        throw new IOException("Download incompleto: " + apk.length() + " de " + len + " bytes");
                    }

                    UpdateTask.progress = 100;

                    // Before applying the update, ensure no active transfers are in flight
                    while (TransferTracker.isBusy(ctx) || LiveHls.hasActiveSessions()) {
                        UpdateTask.state = "waiting_idle";
                        UpdateTask.message = "Atualização baixada. Aguardando transferências e o Torrent Player fecharem para instalar...";
                        try {
                            Thread.sleep(3000);
                        } catch (InterruptedException ignored) { }
                    }

                    if (Flavor.ROOT && RootShell.available()) {
                        UpdateTask.state = "installing";
                        UpdateTask.message = "Installing update via Root... NexShare will restart.";
                        String out = RootShell.main().exec("pm install -r -g " + RootShell.q(apk.getAbsolutePath()), 180000);
                        apk.delete();
                        if (out.toLowerCase(Locale.ROOT).contains("success")) {
                            UpdateTask.state = "done";
                            UpdateTask.message = "Updated successfully! Server is restarting...";
                            try {
                                if (Settings.backgroundRunEnabled(ctx))
                                    RootShell.main().exec("am start-foreground-service -n com.nexshare/.ServerService", 5000);
                            } catch (Exception ignored) { }
                        } else {
                            UpdateTask.state = "error";
                            UpdateTask.error = "Root install failed: " + out.trim();
                        }
                    } else {
                        // A background app cannot reliably open an Activity on Android 10+.
                        // Post a high-priority notification instead; its PendingIntent opens
                        // the system installer when the user taps it.
                        UpdateTask.state = "prompt";
                        UpdateTask.message = "APK baixado. Abra a notificação do NexShare para instalar.";
                        String ver = UpdateTask.version == null || UpdateTask.version.isEmpty()
                            ? "nova versão" : UpdateTask.version;
                        AutoUpdater.get(ctx).notifyUpdateReady(ver, apk);
                    }
                } catch (Exception e) {
                    apk.delete();
                    UpdateTask.state = "error";
                    UpdateTask.error = "Update failed: " + e.getMessage();
                }
            }
        }, "update-install").start();
    }

    // ---------- debrid hub & real-debrid API ----------

    /** Real-Debrid compatible status for the torrent list/info endpoints. */
    private static String rdStatus(String s) {
        if ("choose".equals(s)) return "waiting_files_selection";
        if ("done".equals(s) || "seeding".equals(s)) return "downloaded";
        if ("paused".equals(s)) return "paused";
        if ("error".equals(s)) return "error";
        return "downloading";
    }

    private void handleDebridRest(HttpServer.Request req, HttpServer.Response res) throws IOException {
        res.header("Access-Control-Allow-Origin", "*");
        res.header("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
        res.header("Access-Control-Allow-Headers", "*");
        if ("OPTIONS".equals(req.method)) {
            res.json(200, "{}");
            return;
        }

        String p = req.path;
        String token = getOrCreateStreamToken();
        String host = req.header("host");
        String proto = req.isSecure ? "https" : "http";
        String baseUrl = proto + "://" + (host != null ? host : (MdnsResponder.HOST + ":" + ServerService.PORT));
        String tunnel = tunnelPublicUrl();
        String remoteUrl = tunnel.isEmpty() ? baseUrl : tunnel;

        DownloadManager dm = DownloadManager.get(ctx);
        TorrentEngine te = dm.torrentEngine();

        if (p.equals("/rest/1.0/user")) {
            JSONObject u = new JSONObject();
            put(u, "id", 1);
            put(u, "username", Settings.authMode(ctx).equals(Settings.MODE_PASSWORD) ? Settings.username(ctx) : "nexshare");
            put(u, "email", "nexshare@local");
            put(u, "points", 1000);
            put(u, "locale", "en");
            put(u, "avatar", "");
            put(u, "type", "premium");
            put(u, "premium", 9999999999L);
            put(u, "expiration", "2039-12-31T23:59:59.000Z");
            File storage = DownloadManager.defaultDir();
            put(u, "free_space", TorrentEngine.freeSpace(storage));
            put(u, "total_space", TorrentEngine.totalSpace(storage));
            res.json(200, u.toString());
            return;
        }

        if (p.startsWith("/rest/1.0/torrents/instantAvailability")) {
            String rest = p.substring("/rest/1.0/torrents/instantAvailability".length()).replaceAll("^/+", "");
            JSONObject root = new JSONObject();
            for (String rawHash : rest.split("[/,]")) {
                String hash = rawHash.trim().toLowerCase(Locale.ROOT);
                if (hash.isEmpty()) continue;
                DownloadManager.Task t = dm.findByHash(hash);
                if (t != null) {
                    JSONObject rd = new JSONObject();
                    JSONArray arr = new JSONArray();
                    JSONArray variants = new JSONArray();
                    JSONObject fObj = new JSONObject();
                    put(fObj, "filename", t.name);
                    put(fObj, "filesize", t.total > 0 ? t.total : 1000000L);
                    variants.put(fObj);
                    put(rd, "rd", variants);
                    arr.put(rd);
                    put(root, hash, arr);
                } else {
                    put(root, hash, new JSONObject());
                }
            }
            res.json(200, root.toString());
            return;
        }

        if (p.equals("/rest/1.0/hosts/domains")) {
            JSONObject hosts = new JSONObject();
            JSONArray supported = new JSONArray();
            supported.put("nexshare");
            supported.put("torrent");
            put(hosts, "hosts", supported);
            res.json(200, hosts.toString());
            return;
        }

        if (p.equals("/rest/1.0/time/iso")) {
            res.text(200, "text/plain", isoNow());
            return;
        }

        if (p.equals("/rest/1.0/torrents")) {
            List<DownloadManager.Task> tasks = dm.getTorrentTasks();
            JSONArray arr = new JSONArray();
            for (DownloadManager.Task t : tasks) {
                JSONObject o = new JSONObject();
                put(o, "id", t.id);
                put(o, "filename", t.name);
                put(o, "original_filename", t.name);
                put(o, "hash", t.hash != null ? t.hash.toLowerCase(Locale.ROOT) : "");
                put(o, "bytes", t.total > 0 ? t.total : 0L);
                put(o, "original_bytes", t.total > 0 ? t.total : 0L);
                put(o, "dest", t.dest);
                put(o, "host", "nexshare");
                put(o, "split", 2000);
                put(o, "progress", t.total > 0 ? Math.min(100.0, (t.done * 100.0) / t.total) : 0);
                put(o, "status", rdStatus(t.status));
                put(o, "added", HttpServer.httpDate(t.created));
                put(o, "speed", t.speed);
                put(o, "seeders", t.seeds);

                JSONArray links = new JSONArray();
                if (te != null) {
                    List<JSONObject> files = te.listFiles(t);
                    for (int i = 0; i < files.size(); i++) {
                        links.put(remoteUrl + "/rest/1.0/unrestrict/link?id=" + t.id + "&file=" + i);
                    }
                }
                put(o, "links", links);
                arr.put(o);
            }
            res.json(200, arr.toString());
            return;
        }

        if (p.equals("/rest/1.0/torrents/addMagnet")) {
            String magnet = req.param("magnet");
            if (magnet == null || magnet.isEmpty()) {
                String body = req.bodyString(65536);
                if (body != null) {
                    if (body.startsWith("magnet:")) magnet = body.trim();
                    else if (body.contains("magnet=")) {
                        int idx = body.indexOf("magnet=");
                        magnet = URLDecoder.decode(body.substring(idx + 7).split("&")[0], "UTF-8");
                    } else {
                        try {
                            JSONObject b = new JSONObject(body);
                            magnet = b.optString("magnet");
                        } catch (Exception ignored) { }
                    }
                }
            }
            if (magnet == null || !magnet.startsWith("magnet:")) {
                res.error(400, "invalid magnet link");
                return;
            }
            String hash = magnetHash(magnet);
            DownloadManager.Task existing = dm.findByHash(hash);
            if (existing != null) {
                JSONObject o = new JSONObject();
                put(o, "id", existing.id);
                put(o, "uri", "/rest/1.0/torrents/info/" + existing.id);
                res.json(200, o.toString());
                return;
            }
            // The client may choose the folder at add time (qBittorrent-style dialog).
            DownloadManager.Task t = dm.addUrl(magnet, dlDir(req.param("dest")));
            if (isOn(req, null, "paused")) {
                // qBittorrent style: keep the torrent running only long enough to fetch the
                // metadata, then hold every file ignored until the user confirms the list.
                t.awaitingSelection = true;
                t.status = "metadata";
                dm.save();
            } else if (te != null) {
                te.autoPrioritize(t);
            }
            JSONObject o = new JSONObject();
            put(o, "id", t.id);
            put(o, "uri", "/rest/1.0/torrents/info/" + t.id);
            res.json(200, o.toString());
            return;
        }

        if (p.equals("/rest/1.0/torrents/addTorrent")) {
            byte[] torrentBytes = req.bodyBytes();
            if (torrentBytes == null || torrentBytes.length == 0) {
                res.error(400, "empty torrent body");
                return;
            }
            DownloadManager.Task t = dm.addTorrent(null, torrentBytes, dlDir(req.param("dest")));
            if (isOn(req, null, "paused")) {
                // .torrent already has metadata, but keep the handle alive so the picker
                // can list it; nothing is downloaded while every file is ignored.
                t.awaitingSelection = true;
                t.status = "choose";
                dm.save();
                if (te != null) te.prepareMetadata(t);
            } else if (te != null) {
                te.autoPrioritize(t);
            }
            JSONObject o = new JSONObject();
            put(o, "id", t.id);
            put(o, "uri", "/rest/1.0/torrents/info/" + t.id);
            res.json(200, o.toString());
            return;
        }

        if (p.startsWith("/rest/1.0/torrents/info/")) {
            String id = p.substring("/rest/1.0/torrents/info/".length()).trim();
            DownloadManager.Task t = dm.getTask(id);
            if (t == null) {
                res.error(404, "torrent not found");
                return;
            }
            JSONObject o = new JSONObject();
            put(o, "id", t.id);
            put(o, "filename", t.name);
            put(o, "original_filename", t.name);
            put(o, "hash", t.hash != null ? t.hash.toLowerCase(Locale.ROOT) : "");
            put(o, "bytes", t.total > 0 ? t.total : 0L);
            put(o, "original_bytes", t.total > 0 ? t.total : 0L);
            put(o, "host", "nexshare");
            put(o, "split", 2000);
            put(o, "progress", t.total > 0 ? Math.min(100.0, (t.done * 100.0) / t.total) : 0);
            put(o, "status", rdStatus(t.status));
            put(o, "added", HttpServer.httpDate(t.created));
            put(o, "speed", t.speed);
            put(o, "seeders", t.seeds);
            put(o, "error", t.error == null ? "" : t.error);

            JSONArray filesArr = new JSONArray();
            JSONArray linksArr = new JSONArray();
            if (te != null) {
                List<JSONObject> fList = te.listFiles(t);
                for (int i = 0; i < fList.size(); i++) {
                    JSONObject fi = fList.get(i);
                    JSONObject fo = new JSONObject();
                    put(fo, "id", i + 1);
                    put(fo, "path", "/" + fi.optString("path"));
                    put(fo, "bytes", fi.optLong("size"));
                    put(fo, "done", fi.optLong("done"));
                    put(fo, "selected", fi.optInt("selected", 1));
                    put(fo, "progress", fi.optDouble("progress", 0));
                    filesArr.put(fo);
                    linksArr.put(remoteUrl + "/rest/1.0/unrestrict/link?id=" + t.id + "&file=" + i);
                }
            }
            put(o, "files", filesArr);
            put(o, "links", linksArr);
            res.json(200, o.toString());
            return;
        }

        if (p.startsWith("/rest/1.0/torrents/purgeFile/")) {
            String id = p.substring("/rest/1.0/torrents/purgeFile/".length()).trim();
            DownloadManager.Task t = dm.getTask(id);
            if (t == null) {
                res.error(404, "torrent not found");
                return;
            }
            int idx = -1;
            try {
                idx = Integer.parseInt(req.param("file")) - 1; // 1-based like Real-Debrid
            } catch (Exception ignored) { }
            boolean ok = te != null && te.purgeFile(t, idx);
            dm.save();
            JSONObject o = new JSONObject();
            put(o, "ok", ok);
            put(o, "freeSpace", TorrentEngine.freeSpace(new File(t.dest)));
            put(o, "totalSpace", TorrentEngine.totalSpace(new File(t.dest)));
            res.json(200, o.toString());
            return;
        }

        if (p.startsWith("/rest/1.0/torrents/selectFiles/")) {
            String id = p.substring("/rest/1.0/torrents/selectFiles/".length()).trim();
            DownloadManager.Task t = dm.getTask(id);
            if (t != null && te != null) {
                // Selecting files is the confirmation step for a held torrent (qBittorrent-style
                // add): start it as soon as the choice is applied. A torrent the user paused
                // deliberately (not awaiting selection) stays paused.
                boolean held = t.awaitingSelection;
                String sel = req.param("files");
                if (sel == null) {
                    String body = req.bodyString(65536);
                    if (body != null) {
                        for (String part : body.split("&")) {
                            int eq = part.indexOf('=');
                            if (eq > 0 && "files".equals(part.substring(0, eq).trim())) {
                                sel = URLDecoder.decode(part.substring(eq + 1), "UTF-8");
                                break;
                            }
                        }
                        if (sel == null && body.startsWith("magnet:")) sel = "0";
                    }
                }
                sel = sel == null ? "" : sel.trim();
                if (sel.isEmpty() || "all".equalsIgnoreCase(sel)) {
                    te.setSelection(t, null);
                } else if ("none".equalsIgnoreCase(sel)) {
                    te.setSelection(t, new int[0]);
                } else {
                    java.util.List<Integer> picked = new java.util.ArrayList<>();
                    for (String part : sel.split(",")) {
                        try {
                            int idx = Integer.parseInt(part.trim());
                            // Real-Debrid file ids are 1-based; NexShare indexes files from 0.
                            if (idx >= 1) picked.add(idx - 1);
                        } catch (NumberFormatException ignored) { }
                    }
                    int[] ids = new int[picked.size()];
                    for (int k = 0; k < ids.length; k++) ids[k] = picked.get(k);
                    te.setSelection(t, ids);
                }
                dm.save();
                if (held) dm.resume(t.id);
            }
            res.json(200, "{\"status\":\"ok\"}");
            return;
        }

        if (p.startsWith("/rest/1.0/torrents/delete/") || p.equals("/rest/1.0/torrents/delete")) {
            String id = p.startsWith("/rest/1.0/torrents/delete/")
                ? p.substring("/rest/1.0/torrents/delete/".length()).trim()
                : req.param("id");
            if (id == null || id.isEmpty()) id = req.param("id");
            String files = req.param("files");
            boolean deleteFiles = "1".equals(files) || "true".equalsIgnoreCase(files) || "all".equalsIgnoreCase(files);
            if (id != null) dm.remove(id, deleteFiles);
            res.json(200, "{\"status\":\"ok\"}");
            return;
        }

        if (p.startsWith("/rest/1.0/torrents/pause/") || p.startsWith("/rest/1.0/torrents/resume/")) {
            boolean pause = p.startsWith("/rest/1.0/torrents/pause/");
            String prefix = pause ? "/rest/1.0/torrents/pause/" : "/rest/1.0/torrents/resume/";
            String id = p.substring(prefix.length()).trim();
            if (id.isEmpty()) id = req.param("id");
            if (id != null) {
                try {
                    if (pause) dm.pause(id);
                    else dm.resume(id);
                } catch (Exception e) {
                    res.error(409, e.getMessage());
                    return;
                }
            }
            res.json(200, "{\"status\":\"ok\"}");
            return;
        }

        if (p.equals("/rest/1.0/unrestrict/link")) {
            String taskId = req.param("id");
            int fileIdx = 0;
            try { fileIdx = Integer.parseInt(req.param("file")); } catch (Exception ignored) { }

            if (taskId == null || taskId.isEmpty()) {
                String link = req.param("link");
                if (link == null) {
                    String b = req.bodyString(4096);
                    if (b != null && b.contains("link=")) {
                        link = URLDecoder.decode(b.substring(b.indexOf("link=") + 5).split("&")[0], "UTF-8");
                    }
                }
                if (link != null && link.contains("id=")) {
                    int idIdx = link.indexOf("id=");
                    taskId = link.substring(idIdx + 3).split("&")[0];
                    if (link.contains("file=")) {
                        try {
                            fileIdx = Integer.parseInt(link.substring(link.indexOf("file=") + 5).split("&")[0]);
                        } catch (Exception ignored) { }
                    }
                }
            }

            DownloadManager.Task t = taskId != null ? dm.getTask(taskId) : null;
            if (t == null) {
                List<DownloadManager.Task> list = dm.getTorrentTasks();
                if (!list.isEmpty()) t = list.get(0);
            }

            if (t == null) {
                res.error(404, "torrent not found");
                return;
            }

            if (te != null) te.prioritizeFile(t, fileIdx, t.awaitingSelection);

            String fileName = t.name;
            String streamUrl;
            if ("http".equals(t.type)) {
                streamUrl = t.url;
            } else {
                String filePath = t.name;
                if (te != null) {
                    List<JSONObject> fList = te.listFiles(t);
                    if (fileIdx >= 0 && fileIdx < fList.size()) {
                        JSONObject fi = fList.get(fileIdx);
                        filePath = fi.optString("path", t.name);
                        fileName = fi.optString("name", t.name);
                    }
                }
                File targetFile = new File(new File(t.dest), filePath);
                String streamPath = targetFile.getAbsolutePath();
                // baseUrl = how the caller reached us (LAN or tunnel), so links keep working for them.
                streamUrl = baseUrl + "/api/file?path=" + encodeQuery(streamPath) + "&token=" + token;
            }

            if ("GET".equals(req.method)) {
                res.header("Location", streamUrl);
                res.text(302, "text/plain", "Redirecting to stream: " + streamUrl);
                return;
            }

            JSONObject out = new JSONObject();
            put(out, "id", t.id + "_" + fileIdx);
            put(out, "filename", fileName);
            put(out, "mimeType", mime(fileName));
            put(out, "filesize", t.total);
            put(out, "link", streamUrl);
            put(out, "host", "nexshare");
            put(out, "download", streamUrl + "&dl=1");
            put(out, "streamable", 1);
            res.json(200, out.toString());
            return;
        }

        res.error(404, "not found");
    }

    /** Extracts the info hash from a magnet URI (hex, or base32 on older links). */
    static String magnetHash(String magnet) {
        if (magnet == null) return null;
        int idx = magnet.toLowerCase(Locale.ROOT).indexOf("urn:btih:");
        if (idx < 0) return null;
        int start = idx + 9;
        int end = start;
        while (end < magnet.length()) {
            char c = magnet.charAt(end);
            if (c == '&' || c == '?' || c == '#' || c == ' ') break;
            end++;
        }
        String raw = magnet.substring(start, end).trim();
        if (raw.length() == 40) return raw.toLowerCase(Locale.ROOT);
        if (raw.length() == 32) {
            // base32 -> hex
            try {
                String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
                StringBuilder bits = new StringBuilder();
                for (char c : raw.toUpperCase(Locale.ROOT).toCharArray()) {
                    int v = alphabet.indexOf(c);
                    if (v < 0) return raw.toLowerCase(Locale.ROOT);
                    bits.append(String.format(Locale.ROOT, "%5s", Integer.toBinaryString(v)).replace(' ', '0'));
                }
                StringBuilder hex = new StringBuilder();
                for (int i = 0; i + 4 <= bits.length() && hex.length() < 40; i += 4)
                    hex.append(Character.forDigit(Integer.parseInt(bits.substring(i, i + 4), 2), 16));
                return hex.toString();
            } catch (Exception e) {
                return raw.toLowerCase(Locale.ROOT);
            }
        }
        return raw.toLowerCase(Locale.ROOT);
    }

    private static String isoNow() {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT);
        f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return f.format(new java.util.Date());
    }

    private void debridUnrestrict(HttpServer.Request req, HttpServer.Response res) throws IOException {
        JSONObject body;
        try {
            body = new JSONObject(req.bodyString(65536));
        } catch (Exception e) {
            res.error(400, "bad request");
            return;
        }
        String magnet = body.optString("magnet", "").trim();
        if (magnet.isEmpty()) magnet = body.optString("url", "").trim();
        if (magnet.isEmpty()) {
            res.error(400, "missing magnet link or url");
            return;
        }
        File dest = dlDir(body.optString("dest", null));
        DownloadManager dm = DownloadManager.get(ctx);
        DownloadManager.Task t = dm.addUrl(magnet, dest);
        TorrentEngine te = dm.torrentEngine();
        // Added held on purpose: the file picker must come before any payload byte is
        // downloaded. Metadata still has to flow, so the handle is never paused here.
        t.awaitingSelection = true;
        t.status = "metadata";
        dm.save();
        if (te != null) te.prepareMetadata(t);

        String token = getOrCreateStreamToken();
        String host = req.header("host");
        String proto = req.isSecure ? "https" : "http";
        String baseUrl = proto + "://" + (host != null ? host : (MdnsResponder.HOST + ":" + ServerService.PORT));
        String tunnel = tunnelPublicUrl();
        String remoteUrl = tunnel.isEmpty() ? null : tunnel;

        JSONObject o = new JSONObject();
        put(o, "ok", true);
        put(o, "task", t.toJson());
        put(o, "token", token);
        put(o, "baseUrl", baseUrl);
        put(o, "remoteUrl", remoteUrl);

        put(o, "files", debridFileList(t, te, baseUrl, remoteUrl, token));
        res.json(200, o.toString());
    }

    private void debridFiles(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String id = req.param("id");
        DownloadManager dm = DownloadManager.get(ctx);
        DownloadManager.Task t = dm.getTask(id);
        if (t == null) {
            res.error(404, "task not found");
            return;
        }
        // Refresh progress/metadata before serialising: this is what makes the picker
        // appear as soon as the magnet metadata arrives.
        dm.list();
        t = dm.getTask(id);
        res.json(200, debridPayload(req, t).toString());
    }

    /** Task + file list + stream links, shared by the debrid endpoints. */
    private JSONObject debridPayload(HttpServer.Request req, DownloadManager.Task t) throws IOException {
        DownloadManager dm = DownloadManager.get(ctx);
        TorrentEngine te = dm.torrentEngine();
        String token = getOrCreateStreamToken();
        String host = req.header("host");
        String proto = req.isSecure ? "https" : "http";
        String baseUrl = proto + "://" + (host != null ? host : (MdnsResponder.HOST + ":" + ServerService.PORT));
        String tunnel = tunnelPublicUrl();
        String remoteUrl = tunnel.isEmpty() ? null : tunnel;
        JSONObject o = new JSONObject();
        put(o, "task", t.toJson());
        put(o, "token", token);
        put(o, "baseUrl", baseUrl);
        put(o, "remoteUrl", remoteUrl);
        put(o, "files", debridFileList(t, te, baseUrl, remoteUrl, token));
        return o;
    }

    /** Chooses which files of a torrent download (mode: all | none | videos, or an explicit list). */
    private void debridSelect(HttpServer.Request req, HttpServer.Response res) throws IOException {
        JSONObject body;
        try {
            body = new JSONObject(req.bodyString(1 << 16));
        } catch (Exception e) {
            res.error(400, "bad request");
            return;
        }
        DownloadManager dm = DownloadManager.get(ctx);
        DownloadManager.Task t = dm.getTask(body.optString("id"));
        if (t == null) {
            res.error(404, "task not found");
            return;
        }
        TorrentEngine te = dm.torrentEngine();
        if (te == null) {
            res.error(503, "torrent engine unavailable");
            return;
        }
        String mode = body.optString("mode", "");
        if ("all".equalsIgnoreCase(mode)) {
            te.setSelection(t, null);
        } else if ("none".equalsIgnoreCase(mode)) {
            te.setSelection(t, new int[0]);
        } else if ("videos".equalsIgnoreCase(mode)) {
            List<JSONObject> files = te.listFiles(t);
            java.util.List<Integer> picked = new java.util.ArrayList<>();
            for (int i = 0; i < files.size(); i++) {
                if (TorrentEngine.isVideo(files.get(i).optString("name", ""))) picked.add(i);
            }
            int[] ids = new int[picked.size()];
            for (int k = 0; k < ids.length; k++) ids[k] = picked.get(k);
            te.setSelection(t, ids);
        } else {
            JSONArray arr = body.optJSONArray("files");
            if (arr == null) {
                te.setSelection(t, null);
            } else {
                java.util.List<Integer> picked = new java.util.ArrayList<>();
                for (int i = 0; i < arr.length(); i++) picked.add(arr.optInt(i));
                int[] ids = new int[picked.size()];
                for (int k = 0; k < ids.length; k++) ids[k] = picked.get(k);
                te.setSelection(t, ids);
            }
        }
        dm.save();
        if (body.optBoolean("start", false)) dm.resume(t.id);
        res.json(200, debridPayload(req, t).toString());
    }

    // ------------------------------------------------------------ Nuvio / Stremio addon

    /**
     * Stremio-compatible addon that turns the phone into the debrid resolver:
     * Nuvio asks for streams, we scrape Torrentio, and each result becomes a link that, when
     * played, makes the phone download that exact file (paused until then, so nothing is
     * downloaded just because you browsed).
     */
    private final java.util.Map<String, java.util.Map<String, CachedScraperResult>> scraperCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> scraperRefreshing = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static class CachedScraperResult {
        final JSONObject data;
        final long timestamp;
        CachedScraperResult(JSONObject data) {
            this.data = data;
            this.timestamp = System.currentTimeMillis();
        }
        boolean isExpired(int cacheMinutes) {
            if (cacheMinutes <= 0) return true;
            return System.currentTimeMillis() - timestamp > cacheMinutes * 60_000L;
        }
    }

    private boolean handleAddon(HttpServer.Request req, HttpServer.Response res, String p) throws IOException {
        res.header("Access-Control-Allow-Origin", "*");
        res.header("Access-Control-Allow-Headers", "Content-Type");
        // A tunnel/proxy must never cache the addon negotiation or a transient 503.
        res.header("Cache-Control", "no-store");
        if ("OPTIONS".equals(req.method)) {
            res.header("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
            res.header("Access-Control-Max-Age", "86400");
            res.json(200, "{}");
            return true;
        }
        String rest = p.substring("/addon/".length());
        int slash = rest.indexOf('/');
        String key = slash < 0 ? rest : rest.substring(0, slash);
        String tail = slash < 0 ? "" : rest.substring(slash);
        String apiKey = Settings.apiKey(ctx);
        if (!key.equals(apiKey)) {
            res.error(404, "not found");
            return true;
        }
        if (tail.equals("/manifest.json") || tail.equals("/manifest.json/")) {
            addonManifest(res);
            return true;
        }
        if (tail.equals("/betor/manifest.json") || tail.equals("/betor/manifest.json/")) {
            addonBetorManifest(res);
            return true;
        }
        if (tail.startsWith("/betor/stream/") && tail.endsWith(".json")) {
            addonBetorStreams(req, res, tail, key);
            return true;
        }
        if (tail.startsWith("/stream/") && tail.endsWith(".json")) {
            addonStreams(req, res, tail, key);
            return true;
        }
        if (tail.equals("/stream")) {
            addonStreamFile(req, res, key);
            return true;
        }
        if (tail.equals("/direct")) {
            addonDirectFile(req, res, key);
            return true;
        }
        if (tail.equals("/play") || tail.equals("/play/index.m3u8")) {
            addonPlay(req, res, key);
            return true;
        }
        if (tail.equals("/files") || tail.startsWith("/files/")) {
            addonFiles(req, res, tail, key);
            return true;
        }
        if (tail.equals("/select") || tail.startsWith("/select/")) {
            addonSelect(req, res, tail, key);
            return true;
        }
        if (tail.equals("/health")) {
            addonHealth(req, res);
            return true;
        }
        if (tail.equals("/error")) {
            // Nuvio/Stremio sometimes probe this after a failed playback; answer JSON instead of 404.
            JSONObject e = new JSONObject();
            put(e, "error", "stream indisponivel");
            put(e, "hint", "Confira o NexShare aberto, o Acesso Remoto ligado e escolha outro stream.");
            res.json(200, e.toString());
            return true;
        }
        return false;
    }


    private static String addonFormatBytes(long value) {
        if (value < 1024L) return value + " B";
        double amount = value;
        String[] units = new String[] {"KB", "MB", "GB", "TB"};
        int unit = -1;
        do {
            amount /= 1024.0;
            unit++;
        } while (amount >= 1024.0 && unit < units.length - 1);
        return String.format(Locale.ROOT, "%.1f %s", amount, units[unit]);
    }

    /** Source-only BeTor addon: does not publish catalogs or metadata. */
    private void addonBetorManifest(HttpServer.Response res) throws IOException {
        JSONObject m = new JSONObject();
        put(m, "id", "com.nexshare.betor.streams");
        put(m, "version", "1.1.0");
        put(m, "name", "NexShare BeTor • Fontes");
        put(m, "description", "Somente fontes BeTor para filmes e episódios dos seus catálogos atuais. Não adiciona catálogos nem metadados.");
        JSONArray types = new JSONArray().put("movie").put("series");
        JSONArray prefixes = new JSONArray().put("tt").put("tmdb:");
        put(m, "types", types);
        put(m, "idPrefixes", prefixes);
        JSONObject streamResource = new JSONObject();
        put(streamResource, "name", "stream");
        put(streamResource, "types", types);
        put(streamResource, "idPrefixes", prefixes);
        put(m, "resources", new JSONArray().put(streamResource));
        put(m, "catalogs", new JSONArray());
        res.header("Access-Control-Allow-Origin", "*");
        res.header("Cache-Control", "no-store");
        res.json(200, m.toString());
    }

    /** Indexed BeTor torrents become ordinary NexShare /play HLS URLs. */
    private void addonBetorStreams(HttpServer.Request req, HttpServer.Response res, String tail, String key) throws IOException {
        final long discoveryStarted = System.currentTimeMillis();
        betorDiscoveryRequests.incrementAndGet();
        lastBetorDiscoveryAt = discoveryStarted;
        lastBetorDiscoveryDurationMs = 0L;
        lastBetorDiscoveryType = "";
        lastBetorDiscoveryId = "";
        lastBetorDiscoveryStatus = "Validando consulta BeTor";
        lastBetorDiscoveryError = "";
        lastBetorDiscoveryCandidateCount = 0;
        lastBetorDiscoveryReturnedStreams = 0;
        lastBetorDiscoveryRejectedEpisodeFiles = 0;

        String inner = tail.substring("/betor/stream/".length(), tail.length() - ".json".length());
        int slash = inner.indexOf('/');
        String type = slash < 0 ? "" : inner.substring(0, slash);
        String id = slash < 0 ? "" : inner.substring(slash + 1);
        lastBetorDiscoveryType = type;
        lastBetorDiscoveryId = id;
        res.header("Access-Control-Allow-Origin", "*");

        JSONArray out = new JSONArray();
        int candidateCount = 0;
        int rejectedEpisodeFiles = 0;
        try {
            if ((!type.equals("movie") && !type.equals("series"))
                    || !id.matches("(?i)^(?:tt[0-9]+(?::[0-9]+(?::[0-9]+)?)?|tmdb:[0-9]+(?::[0-9]+(?::[0-9]+)?)?)$")) {
                lastBetorDiscoveryStatus = "Tipo ou ID IMDb/TMDB inválido recebido do Nuvio";
            } else {
                int season = 0, episode = 0;
                String[] idParts = id.split(":");
                // IMDb IDs are tt123:season:episode; TMDB IDs are tmdb:123:season:episode.
                // The "tmdb" prefix and numeric TMDB ID are not season coordinates.
                int coordinateOffset = idParts.length > 0
                    && "tmdb".equalsIgnoreCase(idParts[0]) ? 2 : 1;
                if (idParts.length > coordinateOffset) {
                    try { season = Integer.parseInt(idParts[coordinateOffset]); } catch (Exception ignored) { }
                }
                if (idParts.length > coordinateOffset + 1) {
                    try { episode = Integer.parseInt(idParts[coordinateOffset + 1]); } catch (Exception ignored) { }
                }

                List<BeTorCatalog.Torrent> torrents = BeTorCatalog.torrents(type, id, season, episode);
                candidateCount = torrents.size();
                String base = addonBase(req);
                int max = Settings.addonMaxStreams(ctx);
                for (int i = 0; i < torrents.size() && out.length() < max; i++) {
                    BeTorCatalog.Torrent torrent = torrents.get(i);
                    if (torrent == null || torrent.hash == null || torrent.hash.isEmpty()) continue;
                    // Never let the generic best-file selector choose a different episode.
                    if ("series".equals(type) && season > 0 && episode > 0 && torrent.fileIndex < 0) {
                        rejectedEpisodeFiles++;
                        continue;
                    }
                    boolean directReady = addonCompletedOriginalAvailable(torrent.hash, torrent.fileIndex);
                    int remainingSlots = max - out.length();
                    boolean offerDirect = AddonDeliveryPolicy.shouldEmitDirectVariant(directReady, remainingSlots);
                    int variants = offerDirect ? 2 : 1;
                    for (int variant = 0; variant < variants && out.length() < max; variant++) {
                        boolean direct = offerDirect && variant == 0;
                        JSONObject stream = new JSONObject();
                        put(stream, "name", "BeTor • " + torrent.provider
                            + (direct ? " • Original" : (directReady ? " • HLS compatibilidade" : "")));
                        StringBuilder title = new StringBuilder(torrent.name == null ? "Torrent" : torrent.name);
                        title.append("\nSeeds: ").append(torrent.seeds < 0 ? "?" : String.valueOf(torrent.seeds));
                        title.append(" • Peers: ").append(torrent.peers < 0 ? "?" : String.valueOf(torrent.peers));
                        if (torrent.languages != null && !torrent.languages.isEmpty()) title.append(" • ").append(torrent.languages);
                        if (torrent.size > 0) title.append(" • ").append(addonFormatBytes(torrent.size));
                        if (direct) title.append("\n✓ Torrent completo · arquivo original com HTTP Range");
                        else if (directReady) title.append("\nHLS de compatibilidade · FFmpeg");
                        else title.append("\n▶ reproduzir pelo NexShare");
                        put(stream, "title", title.toString());

                        StringBuilder url = new StringBuilder(base).append("/addon/").append(key)
                            .append(direct ? "/direct?h=" : "/play/index.m3u8?h=").append(torrent.hash)
                            .append("&probe=").append(encodeQuery(newAddonProbeToken()));
                        if (torrent.fileIndex >= 0) url.append("&i=").append(torrent.fileIndex);
                        if (!direct) {
                            List<String> trackers = torrent.trackers;
                            if (trackers == null || trackers.isEmpty()) trackers = addonTrackerUrls(null);
                            StringBuilder joinedTrackers = new StringBuilder();
                            for (String tracker : trackers) {
                                if (tracker == null || tracker.isEmpty()) continue;
                                if (joinedTrackers.length() > 0) joinedTrackers.append('|');
                                joinedTrackers.append(tracker);
                            }
                            if (joinedTrackers.length() > 0) url.append("&tr=").append(encodeQuery(joinedTrackers.toString()));
                        }
                        put(stream, "url", url.toString());

                        JSONObject hints = new JSONObject();
                        put(hints, "notWebReady", false);
                        if (torrent.name != null && !torrent.name.isEmpty()) put(hints, "filename", torrent.name);
                        if (torrent.size > 0) put(hints, "videoSize", torrent.size);
                        put(stream, "behaviorHints", hints);
                        out.put(stream);
                    }
                }
                if (out.length() > 0) {
                    lastBetorDiscoveryStatus = "Fontes BeTor devolvidas ao Nuvio";
                } else if (candidateCount > 0 && rejectedEpisodeFiles > 0) {
                    lastBetorDiscoveryStatus = "Torrents encontrados, mas descartados porque o arquivo do episódio não foi confirmado";
                } else {
                    lastBetorDiscoveryStatus = "BeTor consultado, mas nenhum torrent indexado compatível foi encontrado";
                }
            }
        } catch (Exception e) {
            lastBetorDiscoveryError = e.getMessage() == null ? e.toString() : e.getMessage();
            lastBetorDiscoveryStatus = "Falha ao consultar BeTor";
            android.util.Log.w("NexShare-BeTor", "Falha ao consultar fontes para " + id, e);
        } finally {
            lastBetorDiscoveryCandidateCount = candidateCount;
            lastBetorDiscoveryRejectedEpisodeFiles = rejectedEpisodeFiles;
            lastBetorDiscoveryReturnedStreams = out.length();
            lastBetorDiscoveryDurationMs = System.currentTimeMillis() - discoveryStarted;
        }

        JSONObject result = new JSONObject();
        put(result, "streams", out);
        res.header("Cache-Control", "no-store");
        res.json(200, result.toString());
    }

    private String addonBase(HttpServer.Request req) {
        // Keep the public Host the client used. Only normalize the scheme here: some tunnels
        // terminate TLS and forward the request to the phone over plain HTTP.
        String host = req.header("host");
        String proto = null;
        String fwd = req.header("x-forwarded-proto");
        if (fwd != null) {
            int comma = fwd.indexOf(',');
            if (comma > 0) fwd = fwd.substring(0, comma);
            fwd = fwd.trim();
            if (fwd.equalsIgnoreCase("https") || fwd.equalsIgnoreCase("http")) proto = fwd.toLowerCase(Locale.ROOT);
        }
        if (proto == null) {
            String forwarded = req.header("forwarded");
            if (forwarded != null && forwarded.toLowerCase(Locale.ROOT).contains("proto=https")) proto = "https";
        }
        if (proto == null) {
            String cf = req.header("cf-visitor");
            if (cf != null && cf.toLowerCase(Locale.ROOT).contains("\"scheme\":\"https\"")) proto = "https";
        }
        if (proto == null) {
            String ssl = req.header("x-forwarded-ssl");
            if (ssl != null && ssl.equalsIgnoreCase("on")) proto = "https";
        }
        if (proto == null) proto = req.isSecure ? "https" : "http";
        return proto + "://" + (host != null && !host.trim().isEmpty() ? host : (MdnsResponder.HOST + ":" + ServerService.PORT));
    }

    private String addonScraperUrl() {
        return Settings.addonScraperUrl(ctx);
    }

    private void addonManifest(HttpServer.Response res) throws IOException {
        JSONObject m = new JSONObject();
        put(m, "id", "com.nexshare.debrid");
        put(m, "version", "1.3.0");
        put(m, "name", "NexShare Debrid");
        put(m, "description", "Seu celular como debrid: escolha o stream e ele baixa e entrega na hora. Cache configurável, múltiplos scrapers.");
        put(m, "types", new JSONArray().put("movie").put("series"));
        JSONArray idPrefixes = new JSONArray().put("tt").put("tmdb:");
        JSONObject streamRes = new JSONObject();
        put(streamRes, "name", "stream");
        put(streamRes, "types", new JSONArray().put("movie").put("series"));
        put(streamRes, "idPrefixes", idPrefixes);
        put(m, "resources", new JSONArray().put(streamRes));
        put(m, "idPrefixes", idPrefixes);
        put(m, "catalogs", new JSONArray());
        res.header("Access-Control-Allow-Origin", "*");
        res.json(200, m.toString());
    }

    /** Fetches the configured scraper JSON for a movie/series id with caching. */
    private JSONObject fetchScraperCached(String type, String id) throws IOException {
        id = normalizeAddonId(id);
        int cacheMinutes = Settings.addonCacheMinutes(ctx);
        String cacheKey = type + ":" + id;
        java.util.Map<String, CachedScraperResult> typeCache = scraperCache.computeIfAbsent(type, k -> new java.util.concurrent.ConcurrentHashMap<>());
        String base = addonScraperUrl();
        if (base == null || base.trim().isEmpty()) {
            throw new IOException("Nenhum scraper configurado. Abra Configurar Addon Nuvio e informe o manifesto do CineBiel.");
        }
        // Zero means cache disabled: fetch the configured scraper on every request.
        // Do not keep or return a stale entry when the user explicitly disables caching.
        if (cacheMinutes <= 0) {
            try {
                return fetchScraperJson(base, type, id);
            } catch (IOException first) {
                throw new IOException("O scraper configurado falhou; nenhuma fonte alternativa foi consultada: " + first.getMessage(), first);
            }
        }
        CachedScraperResult cached = typeCache.get(cacheKey);
        if (cached != null) {
            if (!cached.isExpired(cacheMinutes)) {
                return cached.data;
            }
            // Stale-while-revalidate: Nuvio is much more sensitive to a slow addon response
            // than to a few minutes-old Torrentio list. Answer immediately with the old list
            // and refresh it in the background for the next zap/stream list.
            refreshScraperAsync(base, type, id, cacheKey, typeCache);
            return cached.data;
        }
        JSONObject result;
        try {
            // Use only the scraper explicitly configured by the user. Never silently query another provider.
            result = fetchScraperJson(base, type, id);
        } catch (IOException first) {
            throw new IOException("O scraper configurado falhou; nenhuma fonte alternativa foi consultada: " + first.getMessage(), first);
        }
        typeCache.put(cacheKey, new CachedScraperResult(result));
        // Clean old cache entries periodically
        if (typeCache.size() > 200) {
            long now = System.currentTimeMillis();
            for (java.util.Iterator<java.util.Map.Entry<String, CachedScraperResult>> it = typeCache.entrySet().iterator(); it.hasNext(); ) {
                if (it.next().getValue().isExpired(cacheMinutes)) it.remove();
            }
        }
        return result;
    }

    /** Refreshes an expired scraper entry without making Nuvio wait for the configured scraper. */
    private void refreshScraperAsync(String base, String type, String id, String cacheKey,
                                     java.util.Map<String, CachedScraperResult> typeCache) {
        if (!scraperRefreshing.add(cacheKey)) return;
        Thread th = new Thread(() -> {
            try {
                JSONObject fresh = fetchScraperJson(base, type, id);
                typeCache.put(cacheKey, new CachedScraperResult(fresh));
            } catch (Throwable ignored) {
                // Keep serving the stale entry; the next request tries again.
            } finally {
                scraperRefreshing.remove(cacheKey);
            }
        }, "NexShare-scraper-refresh");
        th.setDaemon(true);
        th.start();
    }

    /**
     * Nuvio and some Stremio forks send series ids as tt123/1/1, while Torrentio expects
     * tt123:1:1. A slash reaches Torrentio as a path separator and it answers 404, which used
     * to surface as "Nao consegui falar com o scraper: scraper HTTP 404".
     */
    private static String normalizeAddonId(String id) {
        if (id == null) return "";
        id = id.trim();
        if (id.indexOf('/') >= 0) id = id.replace('/', ':');
        return id;
    }

    private static boolean supportedAddonId(String raw) {
        String id = normalizeAddonId(raw);
        return id.matches("(?i)^tt[0-9]+(?::[0-9]+(?::[0-9]+)?)?$")
            || id.matches("(?i)^tmdb:[0-9]+(?::[0-9]+(?::[0-9]+)?)?$");
    }

    /** Performs one scraper request; caller handles caching and fallback. */
    private JSONObject fetchScraperJson(String base, String type, String id) throws IOException {
        String url = base + "/stream/" + type + "/"
            + java.net.URLEncoder.encode(id, "UTF-8") + ".json";
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", "NexShare/1.1 (Android)");
        c.setRequestProperty("Accept", "application/json");
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) throw new IOException("HTTP " + code + " em " + url);
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > 8 * 1024 * 1024) break;
            }
            in.close();
            if (code >= 400) throw new IOException("scraper HTTP " + code + " em " + url);
            try {
                return new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
            } catch (org.json.JSONException e) {
                throw new IOException("invalid JSON from scraper", e);
            }
        } finally {
            c.disconnect();
        }
    }

    /** Returns tracker URLs supplied by CineBiel, or a small public fallback set if absent. */
    private static List<String> addonTrackerUrls(HttpServer.Request req) {
        java.util.LinkedHashSet<String> trackers = new java.util.LinkedHashSet<>();
        if (req != null) {
            for (String raw : req.params("tr")) {
                if (raw == null) continue;
                for (String s : raw.split("\\|")) {
                    s = s.trim();
                    if (!s.isEmpty() && !s.startsWith("dht:")) trackers.add(s);
                }
            }
        }
        if (trackers.isEmpty()) {
            Collections.addAll(trackers, DEFAULT_ADDON_TRACKERS);
        }
        return new ArrayList<>(trackers);
    }

    /** Builds the addon magnet, preserving CineBiel tracker hints and supplying fallbacks when absent. */
    private static String addonMagnet(HttpServer.Request req, String hash) {
        StringBuilder m = new StringBuilder("magnet:?xt=urn:btih:").append(hash);
        int n = 0;
        for (String tr : addonTrackerUrls(req)) {
            if (n++ >= 25) break;
            m.append("&tr=").append(encodeQuery(tr));
        }
        return m.toString();
    }

    private void addonStreams(HttpServer.Request req, HttpServer.Response res, String tail, String key) throws IOException {
        String inner = tail.substring("/stream/".length(), tail.length() - ".json".length());
        int slash = inner.indexOf('/');
        String type = slash < 0 ? "" : inner.substring(0, slash);
        String id = slash < 0 ? "" : inner.substring(slash + 1);
        res.header("Access-Control-Allow-Origin", "*");
        if ((!type.equals("movie") && !type.equals("series")) || !supportedAddonId(id)) {
            res.json(200, "{\"streams\":[]}");
            return;
        }
        JSONArray out = new JSONArray();
        String error = null;
        try {
            JSONObject body = fetchScraperCached(type, id);
            JSONArray list = body.optJSONArray("streams");
            String base = addonBase(req);
            int maxStreams = Settings.addonMaxStreams(ctx);
            if (list != null) {
                for (int i = 0; i < list.length() && out.length() < maxStreams; i++) {
                    JSONObject st = list.optJSONObject(i);
                    if (st == null) continue;
                    String hash = st.optString("infoHash", "");
                    if (hash != null && !hash.isEmpty()) {
                        JSONObject o = new JSONObject();
                        put(o, "name", st.optString("name", "NexShare"));
                        String title = st.optString("title", "");
                        put(o, "title", (title.isEmpty() ? "" : title + "\n") + "▶ desbridar no celular (NexShare)");
                        JSONObject hints = st.optJSONObject("behaviorHints");
                        JSONObject merged = hints != null ? new JSONObject(hints.toString()) : new JSONObject();
                        merged.put("notWebReady", false);
                        o.put("behaviorHints", merged);

                        int fidx = st.optInt("fileIdx", -1);
                        boolean directReady = addonCompletedOriginalAvailable(hash, fidx);
                        int remainingSlots = maxStreams - out.length();
                        boolean offerDirect = AddonDeliveryPolicy.shouldEmitDirectVariant(directReady, remainingSlots);
                        int variants = offerDirect ? 2 : 1;
                        for (int variant = 0; variant < variants && out.length() < maxStreams; variant++) {
                            boolean direct = offerDirect && variant == 0;
                            JSONObject candidate = new JSONObject(o.toString());
                            String candidateName = st.optString("name", "NexShare");
                            if (direct) candidateName += " • Original";
                            else if (directReady) candidateName += " • HLS compatibilidade";
                            put(candidate, "name", candidateName);
                            String candidateTitle = st.optString("title", "");
                            if (direct) candidateTitle += (candidateTitle.isEmpty() ? "" : "\n")
                                + "✓ Torrent completo · arquivo original com HTTP Range";
                            else if (directReady) candidateTitle += (candidateTitle.isEmpty() ? "" : "\n")
                                + "HLS de compatibilidade · FFmpeg";
                            put(candidate, "title", (candidateTitle.isEmpty() ? "" : candidateTitle + "\n")
                                + "▶ desbridar no celular (NexShare)");

                            StringBuilder u = new StringBuilder(base).append("/addon/").append(key)
                                .append(direct ? "/direct?h=" : "/play/index.m3u8?h=").append(hash);
                            u.append("&probe=").append(encodeQuery(newAddonProbeToken()));
                            if (fidx >= 0) u.append("&i=").append(fidx);
                            if (!direct) {
                                JSONArray sources = st.optJSONArray("sources");
                                StringBuilder trackers = new StringBuilder();
                                if (sources != null) {
                                    for (int j = 0; j < sources.length(); j++) {
                                        String source = sources.optString(j, "");
                                        if (source.startsWith("tracker:")) {
                                            if (trackers.length() > 0) trackers.append('|');
                                            trackers.append(source.substring(8));
                                        }
                                    }
                                }
                                if (trackers.length() > 0) u.append("&tr=").append(encodeQuery(trackers.toString()));
                            }
                            put(candidate, "url", u.toString());
                            out.put(candidate);
                        }
                    } else {
                        String direct = st.optString("url", "");
                        if (direct != null && !direct.isEmpty()) out.put(st);
                    }
                }
            }
        } catch (Exception e) {
            error = e.getMessage();
        }
        if (out.length() == 0 && error != null) {
            JSONObject o = new JSONObject();
            put(o, "name", "NexShare ⚠");
            put(o, "title", "Não consegui falar com o scraper: " + error);
            put(o, "url", addonBase(req) + "/addon/" + key + "/play?h=0000000000000000000000000000000000000000");
            out.put(o);
        }
        JSONObject result = new JSONObject();
        put(result, "streams", out);
        res.json(200, result.toString());
    }

    /** Returns file list for a torrent so the user can pick which file to play. */
    private void addonFiles(HttpServer.Request req, HttpServer.Response res, String tail, String key) throws IOException {
        String hash = tail.equals("/files") ? req.param("h") : tail.substring("/files/".length());
        if (hash == null || hash.length() < 20) {
            res.error(400, "hash invalido");
            return;
        }
        hash = hash.toLowerCase(Locale.ROOT);
        DownloadManager dm = DownloadManager.get(ctx);
        DownloadManager.Task t = dm.findByHash(hash);
        if (t == null) {
            // Metadata only: the addon asked for the file list, not for a download yet.
            t = dm.addUrl(addonMagnet(req, hash), DownloadManager.defaultDir());
            t.fromAddon = true;
            t.awaitingSelection = true;
            dm.save();
        } else if (t.status.equals("paused") && dm.torrentEngine() != null
                && dm.torrentEngine().listFiles(t).isEmpty()) {
            dm.resume(t.id); // a paused magnet cannot fetch metadata
        }
        TorrentEngine te = dm.torrentEngine();
        if (te == null) {
            res.error(503, "torrent engine unavailable");
            return;
        }
        te.ensureTrackers(t, addonTrackerUrls(req));
        // A newly-added magnet is held in metadata-only mode. Explicitly make its
        // native handle auto-managed and resumed before waiting for the file list.
        if (t.fromAddon && t.selected == null && te.listFiles(t).isEmpty()) {
            t.awaitingSelection = true;
            t.status = "metadata";
            te.prepareMetadata(t);
            dm.save();
        }
        int timeoutMs = Settings.addonMetadataTimeoutMs(ctx);
        long deadline = System.currentTimeMillis() + timeoutMs;
        List<JSONObject> files = te.listFiles(t);
        while (files.isEmpty() && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(300); } catch (InterruptedException e) { break; }
            files = te.listFiles(t);
        }
        if (files.isEmpty()) {
            res.json(200, "{\"files\":[],\"status\":\"metadata_pending\"}");
            return;
        }
        JSONArray arr = new JSONArray();
        for (int i = 0; i < files.size(); i++) {
            JSONObject fi = files.get(i);
            JSONObject o = new JSONObject();
            put(o, "index", i);
            put(o, "name", fi.optString("name"));
            put(o, "path", fi.optString("path"));
            put(o, "size", fi.optLong("size", 0));
            put(o, "progress", fi.optDouble("progress", 0));
            put(o, "selected", fi.optInt("selected", 1));
            put(o, "isVideo", TorrentEngine.isVideo(fi.optString("name", "")));
            arr.put(o);
        }
        JSONObject result = new JSONObject();
        put(result, "files", arr);
        put(result, "hash", hash);
        put(result, "taskId", t.id);
        res.header("Access-Control-Allow-Origin", "*");
        res.json(200, result.toString());
    }

    /** Selects a file and starts streaming it. */
    private void addonSelect(HttpServer.Request req, HttpServer.Response res, String tail, String key) throws IOException {
        String hash = req.param("h");
        String idxStr = req.param("i");
        if (hash == null || hash.length() < 20 || idxStr == null) {
            res.error(400, "parametros invalidos");
            return;
        }
        int idx;
        try { idx = Integer.parseInt(idxStr); } catch (Exception e) { res.error(400, "indice invalido"); return; }
        hash = hash.toLowerCase(Locale.ROOT);
        DownloadManager dm = DownloadManager.get(ctx);
        DownloadManager.Task t = dm.findByHash(hash);
        if (t == null) {
            res.error(404, "torrent nao encontrado");
            return;
        }
        TorrentEngine te = dm.torrentEngine();
        if (te == null) {
            res.error(503, "torrent engine unavailable");
            return;
        }
        List<JSONObject> files = te.listFiles(t);
        if (idx < 0 || idx >= files.size()) {
            res.error(404, "arquivo nao encontrado");
            return;
        }
        // Only narrow selection for addon-created torrents
        if (t.fromAddon && t.selected == null) te.setSelection(t, new int[]{idx});
        te.prioritizeFile(t, idx, t.awaitingSelection);
        dm.resume(t.id);
        dm.save();
        String path = files.get(idx).optString("fullPath");
        String url = addonBase(req) + "/api/file?path=" + encodeQuery(path) + "&token=" + key;
        res.header("Access-Control-Allow-Origin", "*");
        res.json(200, "{\"url\":\"" + url + "\",\"fileIndex\":" + idx + "}");
    }

    /** Health check endpoint for the addon; ?test=1 also queries the scraper for real. */
    private void addonHealth(HttpServer.Request req, HttpServer.Response res) throws IOException {
        JSONObject o = new JSONObject();
        put(o, "status", "ok");
        put(o, "scraper", addonScraperUrl());
        put(o, "cacheMinutes", Settings.addonCacheMinutes(ctx));
        put(o, "maxStreams", Settings.addonMaxStreams(ctx));
        put(o, "metadataTimeoutMs", Math.min(7000, Math.max(5000, Settings.addonMetadataTimeoutMs(ctx))));
        put(o, "autoCleanup", Settings.addonAutoCleanupEnabled(ctx));
        put(o, "cleanupIdleSeconds", Settings.addonCleanupIdleSeconds(ctx));
        put(o, "hlsAheadMiB", Settings.addonHlsAheadLimitMiB(ctx));
        put(o, "hlsAheadAuto", Settings.addonHlsAheadAutoEnabled(ctx));
        put(o, "hlsAheadConfiguredMiB", Settings.addonHlsAheadConfiguredMiB(ctx));
        put(o, "hlsAheadStorageFreeBytes", Settings.addonHlsStorageAvailableBytes(ctx));
        put(o, "manifestPath", "/addon/" + Settings.apiKey(ctx) + "/manifest.json");
        boolean test = isOn(req, null, "test");
        boolean ok = true;
        if (test) {
            long t0 = System.currentTimeMillis();
            try {
                JSONObject body = fetchScraperCached("movie", "tt0111161");
                JSONArray list = body.optJSONArray("streams");
                put(o, "scraperOk", true);
                put(o, "scraperStreams", list == null ? 0 : list.length());
            } catch (Exception e) {
                ok = false;
                put(o, "scraperOk", false);
                put(o, "scraperError", e.getMessage());
            }
            put(o, "scraperMs", System.currentTimeMillis() - t0);
        }
        put(o, "ok", ok);
        res.header("Access-Control-Allow-Origin", "*");
        res.json(200, o.toString());
    }

    /** Real-time view of Nuvio requests, live HLS processes and torrent tasks. */
    private void addonActivity(HttpServer.Response res) throws IOException {
        DownloadManager dm = DownloadManager.get(ctx);
        dm.list();
        ActiveAddonHlsMatch activeMatch = findActiveAddonHlsSession(lastAddonHash, -1);
        LiveHls.Session hls = activeMatch == null ? null : activeMatch.session;
        if (hls != null) lastAddonHlsSessionId = hls.id;
        DownloadManager.Task activeTask = lastAddonHash.isEmpty() ? null : dm.findByHash(lastAddonHash);
        if (activeTask != null) {
            lastAddonTorrentBytes = activeTask.done;
            lastAddonTaskStatus = activeTask.status == null ? "" : activeTask.status;
        }
        JSONObject out = new JSONObject();
        try {
            android.content.pm.PackageInfo packageInfo = ctx.getPackageManager()
                .getPackageInfo(ctx.getPackageName(), 0);
            put(out, "version", packageInfo.versionName == null ? "" : packageInfo.versionName);
        } catch (Throwable ignored) { }
        put(out, "activeStreams", activeAddonStreams.get() + LiveHls.activeSessions());
        put(out, "activeAddonRequests", activeAddonStreams.get());
        put(out, "activeHlsSessions", LiveHls.activeSessions());
        put(out, "lastAddonRequestId", lastAddonRequestId);
        put(out, "lastAddonRequestStartedAt", lastAddonRequestStartedAt);
        put(out, "lastAddonRequestInFlight", lastAddonRequestInFlight);
        put(out, "lastAddonRequestStage", lastAddonRequestStage);
        put(out, "lastAddonRequestStageAt", lastAddonRequestStageAt);
        long diagNow = System.currentTimeMillis();
        put(out, "lastAddonRequestAgeMs", lastAddonRequestAt > 0
            ? Math.max(0L, diagNow - lastAddonRequestAt) : 0L);
        put(out, "lastAddonRequestStageAgeMs", lastAddonRequestStageAt > 0
            ? Math.max(0L, diagNow - lastAddonRequestStageAt) : 0L);
        put(out, "probeRequests", addonProbeRequests.get());
        put(out, "lastProbeAt", lastAddonProbeAt);
        put(out, "addonPlayRequests", addonPlayRequests.get());
        put(out, "betorDiscoveryRequests", betorDiscoveryRequests.get());
        put(out, "lastBetorDiscoveryAt", lastBetorDiscoveryAt);
        put(out, "lastBetorDiscoveryDurationMs", lastBetorDiscoveryDurationMs);
        put(out, "lastBetorDiscoveryType", lastBetorDiscoveryType);
        put(out, "lastBetorDiscoveryId", lastBetorDiscoveryId);
        put(out, "lastBetorDiscoveryStatus", lastBetorDiscoveryStatus);
        put(out, "lastBetorDiscoveryError", lastBetorDiscoveryError);
        put(out, "lastBetorDiscoveryCandidateCount", lastBetorDiscoveryCandidateCount);
        put(out, "lastBetorDiscoveryReturnedStreams", lastBetorDiscoveryReturnedStreams);
        put(out, "lastBetorDiscoveryRejectedEpisodeFiles", lastBetorDiscoveryRejectedEpisodeFiles);
        put(out, "betorCatalogDiagnostics", BeTorCatalog.diagnostics());
        put(out, "addonPlayNuvioRequests", addonPlayNuvioRequests.get());
        put(out, "addonPlayGstreamerRequests", addonPlayGstreamerRequests.get());
        put(out, "lastAddonPlayRequestAt", lastAddonPlayRequestAt);
        put(out, "lastAddonPlayMethod", lastAddonPlayMethod);
        put(out, "lastAddonPlayUserAgent", lastAddonPlayUserAgent);
        put(out, "lastAddonPlayRange", lastAddonPlayRange);
        put(out, "bytesSentTotal", addonBytesSentTotal.get());
        put(out, "autoCleanup", Settings.addonAutoCleanupEnabled(ctx));
        put(out, "cleanupIdleSeconds", Settings.addonCleanupIdleSeconds(ctx));
        put(out, "hlsAheadMiB", Settings.addonHlsAheadLimitMiB(ctx));
        put(out, "hlsAheadAuto", Settings.addonHlsAheadAutoEnabled(ctx));
        put(out, "hlsAheadConfiguredMiB", Settings.addonHlsAheadConfiguredMiB(ctx));
        put(out, "hlsAheadStorageFreeBytes", Settings.addonHlsStorageAvailableBytes(ctx));
        put(out, "bytesSentThisRequest", hls != null
            ? hls.httpBytesSent() : addonBytesSentThisRequest.get());
        put(out, "lastRequestAt", lastAddonRequestAt);
        put(out, "lastRequestEndedAt", lastAddonRequestEndedAt);
        put(out, "hlsPlaylistRequests", hlsPlaylistRequests.get());
        put(out, "hlsSegmentRequests", hlsSegmentRequests.get());
        put(out, "lastHlsRequestAt", lastHlsRequestAt);
        put(out, "lastHlsRequest", lastHlsRequest);
        put(out, "lastHlsResponseStatus", lastHlsResponseStatus);
        put(out, "lastHlsStartupWaitMs", lastHlsStartupWaitMs);
        put(out, "hls503PlaylistResponses", hls503PlaylistResponses.get());
        put(out, "hls503SegmentResponses", hls503SegmentResponses.get());
        put(out, "hlsStartupWaitingPlaylistResponses", hlsStartupWaitingPlaylistResponses.get());
        put(out, "lastHlsResponseReason", lastHlsResponseReason);
        put(out, "lastHlsUserAgent", lastHlsUserAgent);
        put(out, "lastHlsRequestPath", lastHlsRequestPath);
        put(out, "lastHlsRequestRange", lastHlsRequestRange);
        put(out, "lastHlsRequestHost", lastHlsRequestHost);
        put(out, "lastHlsRequestForwardedProto", lastHlsRequestForwardedProto);
        put(out, "lastHlsRequestRefererPath", lastHlsRequestRefererPath);
        put(out, "lastHlsPlaylistBytes", lastHlsPlaylistBytes);
        put(out, "lastHlsPlaylistSegmentCount", lastHlsPlaylistSegmentCount);
        put(out, "lastHlsPlaylistFirstSegmentUrl", lastHlsPlaylistFirstSegmentUrl);
        put(out, "lastHlsPlaylistPreview", lastHlsPlaylistPreview);
        put(out, "lastHlsPlaylistContentType", lastHlsPlaylistContentType);
        put(out, "lastHlsPlaylistHasHeader", lastHlsPlaylistHasHeader);
        put(out, "lastHlsPlaylistHasExtInf", lastHlsPlaylistHasExtInf);
        put(out, "lastHash", lastAddonHash);
        put(out, "lastFile", hls != null && hls.source != null ? hls.source.getName() : lastAddonFile);
        put(out, "lastStatus", lastAddonStatus);
        put(out, "lastError", lastAddonError);
        put(out, "taskStatus", hls != null && hls.ref != null
            ? hls.ref.status() : lastAddonTaskStatus);
        put(out, "mediaType", lastAddonMediaType);
        put(out, "deliveryMode", lastAddonDeliveryMode);
        put(out, "torrentComplete", lastAddonTorrentComplete);
        put(out, "conversion", hls != null || lastAddonConversion);
        put(out, "torrentBytes", activeTask != null ? activeTask.done : lastAddonTorrentBytes);
        put(out, "fileBytes", hls != null && hls.ref != null
            ? hls.ref.downloaded() : lastAddonFileBytes);
        put(out, "contiguousBytes", hls != null && hls.ref != null
            ? hls.ref.contiguous() : lastAddonContiguousBytes);
        put(out, "sourceLength", hls != null && hls.ref != null ? hls.ref.size() : lastAddonSourceLength);
        put(out, "sourceExists", hls != null && hls.source != null ? hls.source.isFile() : lastAddonSourceExists);
        if (activeTask != null) {
            put(out, "torrentPieceIsolation", activeTask.addonPieceIsolationReady);
            put(out, "torrentPieceWindowFile", activeTask.addonPieceIsolationFile);
            put(out, "torrentPieceWindowStart", activeTask.addonPieceWindowStart);
            put(out, "torrentPieceWindowEnd", activeTask.addonPieceWindowEnd);
            put(out, "torrentPieceWindowPieces", activeTask.addonPieceWindowPieces);
            put(out, "torrentPieceWindowBytes", activeTask.addonPieceWindowBytes);
            put(out, "torrentSpeed", activeTask.speed);
            put(out, "torrentUploadSpeed", activeTask.upSpeed);
            put(out, "torrentPeers", activeTask.peers);
            put(out, "torrentSeeds", activeTask.seeds);
        } else {
            put(out, "torrentPieceIsolation", false);
            put(out, "torrentPieceWindowFile", -1);
            put(out, "torrentPieceWindowStart", -1);
            put(out, "torrentPieceWindowEnd", -1);
            put(out, "torrentPieceWindowPieces", 0);
            put(out, "torrentPieceWindowBytes", 0);
            put(out, "torrentSpeed", 0);
            put(out, "torrentUploadSpeed", 0);
            put(out, "torrentPeers", 0);
            put(out, "torrentSeeds", 0);
        }
        if (hls != null) {
            double maxHlsSegmentSeconds = LiveHls.maxPlaylistSegmentDurationSeconds(hls);
            put(out, "hlsTargetDurationSeconds", LiveHls.targetDurationSeconds());
            put(out, "hlsMaxSegmentDurationSeconds", maxHlsSegmentSeconds);
            put(out, "hlsTargetDurationMeasured", maxHlsSegmentSeconds > 0.0);
            put(out, "hlsTargetDurationCompliant",
                HlsPlaylistDurationPolicy.isTargetDurationCompliant(
                    maxHlsSegmentSeconds, LiveHls.targetDurationSeconds()));
            put(out, "ffmpegAheadBytes", hls.aheadBytes());
            put(out, "ffmpegAheadLimitBytes", hls.aheadLimitBytes);
            put(out, "ffmpegState", hls.state);
            put(out, "ffmpegError", hls.errorTail());
            put(out, "ffmpegInputBytes", hls.inputBytes());
            put(out, "ffmpegOutputBytes", hls.generatedBytes());
            put(out, "ffmpegExitCode", hls.exitCode);
            put(out, "hlsSession", hls.id);
            put(out, "hlsSegments", hls.generatedSegments());
            put(out, "hlsHttpBytesSent", hls.httpBytesSent());
            put(out, "hlsProcessAlive", hls.processAlive());
            put(out, "hlsSessionSplitByTime", hls.splitByTime);
            put(out, "hlsSessionPlaylistRequests", hls.playlistRequests());
            put(out, "hlsSessionSegmentRequests", hls.segmentRequests());
            put(out, "hlsSessionLastPlaylistAt", hls.lastPlaylistAt());
            put(out, "hlsSessionLastSegmentAt", hls.lastSegmentAt());
            put(out, "hlsSessionLastSegmentResponseAt", hls.lastSegmentResponseAt());
            put(out, "hlsSessionLastSegmentName", hls.lastSegmentName());
            put(out, "hlsSessionLastSegmentStatus", hls.lastSegmentStatus());
            put(out, "hlsSessionLastSegmentBytes", hls.lastSegmentBytes());
            put(out, "hlsSessionHighestGeneratedSegment", hls.highestGeneratedSegmentNumber());
            put(out, "hlsSessionLastRequestedSegment", hls.lastRequestedSegmentNumber());
            put(out, "hlsSessionLastSuccessfullyServedSegment", hls.lastSuccessfullyServedSegmentNumber());
            put(out, "hlsSessionSegmentLag", hls.segmentLag());
            put(out, "hlsSessionSegmentLagLimit", hls.segmentLagLimit());
            put(out, "hlsSessionWaitingForClientSegments", hls.waitingForClientSegments());
            put(out, "hlsSessionBackpressurePauseCount", hls.segmentBackpressurePauseCount());
            put(out, "hlsSessionBackpressureLastPauseAt", hls.segmentBackpressureLastPauseAt());
            put(out, "hlsSessionPlaylistSegmentCount", hls.lastPlaylistSegmentCount());
            put(out, "hlsSessionPlaylistFirstSegment", hls.lastPlaylistFirstSegment());
            put(out, "hlsSessionPlaylistLastSegment", hls.lastPlaylistLastSegment());
        } else {
            put(out, "hlsTargetDurationSeconds", LiveHls.targetDurationSeconds());
            put(out, "hlsMaxSegmentDurationSeconds", 0.0);
            put(out, "hlsTargetDurationMeasured", false);
            put(out, "hlsTargetDurationCompliant", false);
            put(out, "ffmpegAheadBytes", 0);
            put(out, "ffmpegAheadLimitBytes", Settings.addonHlsAheadLimitBytes(ctx));
            put(out, "ffmpegState", LiveRemux.lastState());
            put(out, "ffmpegError", LiveRemux.lastError());
            put(out, "ffmpegInputBytes", LiveRemux.lastInputBytes());
            put(out, "ffmpegOutputBytes", LiveRemux.lastOutputBytes());
            put(out, "ffmpegExitCode", LiveRemux.lastExitCode());
            put(out, "hlsSession", "");
            put(out, "hlsSegments", 0);
            put(out, "hlsHttpBytesSent", 0);
            put(out, "hlsProcessAlive", false);
            put(out, "hlsSessionSplitByTime", false);
            put(out, "hlsSessionPlaylistRequests", 0);
            put(out, "hlsSessionSegmentRequests", 0);
            put(out, "hlsSessionLastPlaylistAt", 0);
            put(out, "hlsSessionLastSegmentAt", 0);
            put(out, "hlsSessionLastSegmentResponseAt", 0);
            put(out, "hlsSessionLastSegmentName", "");
            put(out, "hlsSessionLastSegmentStatus", 0);
            put(out, "hlsSessionLastSegmentBytes", 0);
            put(out, "hlsSessionHighestGeneratedSegment", -1);
            put(out, "hlsSessionLastRequestedSegment", -1);
            put(out, "hlsSessionLastSuccessfullyServedSegment", -1);
            put(out, "hlsSessionSegmentLag", 0);
            put(out, "hlsSessionSegmentLagLimit", HlsBackpressurePolicy.MAX_SEGMENTS_AHEAD);
            put(out, "hlsSessionWaitingForClientSegments", false);
            put(out, "hlsSessionBackpressurePauseCount", 0);
            put(out, "hlsSessionBackpressureLastPauseAt", 0);
            put(out, "hlsSessionPlaylistSegmentCount", 0);
            put(out, "hlsSessionPlaylistFirstSegment", -1);
            put(out, "hlsSessionPlaylistLastSegment", -1);
        }
        JSONArray tasks = new JSONArray();
        for (DownloadManager.Task task : dm.getTorrentTasks()) {
            if (!task.fromAddon) continue;
            JSONObject item = task.toJson();
            put(item, "streaming", task.priorityFile >= 0);
            put(item, "priorityFile", task.priorityFile);
            if (task.hash != null && task.hash.equalsIgnoreCase(lastAddonHash)
                    && task.priorityFile >= 0) {
                TorrentEngine engine = dm.torrentEngine();
                if (engine != null) put(item, "pieceDiagnostics", engine.pieceDiagnostics(task));
            }
            tasks.put(item);
        }
        put(out, "tasks", tasks);
        res.header("Cache-Control", "no-store");
        res.json(200, out.toString());
    }

    /** Updates addon settings from the web UI. */
    private void addonSettings(HttpServer.Request req, HttpServer.Response res) throws IOException {
        if (!"POST".equals(req.method)) {
            res.error(405, "method not allowed");
            return;
        }
        JSONObject body;
        try {
            body = new JSONObject(req.bodyString(4096));
        } catch (Exception e) {
            res.error(400, "bad request");
            return;
        }
        boolean scraperUrlChanged = false;
        if (body.has("scraperUrl")) {
            String previousUrl = Settings.addonScraperUrl(ctx);
            String url = body.optString("scraperUrl", "").trim();
            Settings.setAddonScraperUrl(ctx, url);
            scraperUrlChanged = !previousUrl.equals(Settings.addonScraperUrl(ctx));
        }
        if (body.has("cacheMinutes")) {
            int minutes = body.optInt("cacheMinutes", 10);
            Settings.setAddonCacheMinutes(ctx, minutes);
        }
        if (body.has("maxStreams")) {
            int max = body.optInt("maxStreams", 30);
            Settings.setAddonMaxStreams(ctx, max);
        }
        if (body.has("metadataTimeoutMs")) {
            int ms = body.optInt("metadataTimeoutMs", 7000);
            Settings.setAddonMetadataTimeoutMs(ctx, Math.min(7000, Math.max(5000, ms)));
        }
        if (body.has("autoCleanup")) {
            Settings.setAddonAutoCleanupEnabled(ctx, body.optBoolean("autoCleanup", true));
        }
        if (body.has("cleanupIdleSeconds")) {
            Settings.setAddonCleanupIdleSeconds(ctx, body.optInt("cleanupIdleSeconds", 60));
        }
        boolean hlsAheadChanged = false;
        if (body.has("hlsAheadAuto")) {
            Settings.setAddonHlsAheadAutoEnabled(ctx, body.optBoolean("hlsAheadAuto", true));
            hlsAheadChanged = true;
        }
        if (body.has("hlsAheadMiB")) {
            Settings.setAddonHlsAheadLimitMiB(ctx, body.optInt("hlsAheadMiB", 512));
            hlsAheadChanged = true;
        }
        int activeHlsLimitsUpdated = hlsAheadChanged
            ? LiveHls.refreshAddonAheadLimits(ctx) : 0;
        // Only changing the scraper endpoint invalidates cached source results.
        // Saving cleanup/buffer settings must not silently change the torrent choices
        // returned for the same title on the next Nuvio request.
        if (scraperUrlChanged) scraperCache.clear();
        JSONObject saved = new JSONObject();
        put(saved, "ok", true);
        put(saved, "hlsAheadAuto", Settings.addonHlsAheadAutoEnabled(ctx));
        put(saved, "hlsAheadMiB", Settings.addonHlsAheadLimitMiB(ctx));
        put(saved, "hlsAheadConfiguredMiB", Settings.addonHlsAheadConfiguredMiB(ctx));
        put(saved, "hlsAheadStorageFreeBytes", Settings.addonHlsStorageAvailableBytes(ctx));
        put(saved, "activeHlsLimitsUpdated", activeHlsLimitsUpdated);
        res.json(200, saved.toString());
    }

    /** Removes only temporary torrents created through the Nuvio addon. */
    private void addonCleanup(HttpServer.Request req, HttpServer.Response res) throws IOException {
        if (!"POST".equals(req.method)) {
            res.error(405, "method not allowed");
            return;
        }
        int removed = DownloadManager.get(ctx).cleanupAddonEphemeralNow();
        JSONObject out = new JSONObject();
        put(out, "ok", true);
        put(out, "removed", removed);
        res.json(200, out.toString());
    }


    /** A file in NexShare-owned temporary playback storage; arbitrary user paths are never accepted. */
    private static final class TemporaryFileCandidate {
        String id, category, name, location, taskId, blockedReason;
        File file, root;
        long size, modifiedAt;
        boolean deletable;
    }

    private List<TemporaryFileCandidate> collectTemporaryStorageCandidates() {
        List<TemporaryFileCandidate> out = new ArrayList<>();
        DownloadManager dm = DownloadManager.get(ctx);
        Map<String, DownloadManager.Task> ephemeralTasks = new HashMap<>();
        Set<String> referencedHashes = new HashSet<>();
        try {
            for (DownloadManager.Task task : dm.getTorrentTasks()) {
                if (task == null) continue;
                if (task.hash != null) referencedHashes.add(task.hash.toLowerCase(Locale.ROOT));
                if (task.ephemeral) ephemeralTasks.put(task.id, task);
            }
        } catch (Throwable ignored) { }

        long now = System.currentTimeMillis();
        long idleMs = Math.max(10, Settings.addonCleanupIdleSeconds(ctx)) * 1000L;
        File torrentRoot = new File(ctx.getFilesDir(), "torrentplayer");
        File[] torrentDirs = torrentRoot.listFiles();
        if (torrentDirs != null) {
            for (File dir : torrentDirs) {
                if (!dir.isDirectory()) continue;
                DownloadManager.Task task = ephemeralTasks.get(dir.getName());
                if (task == null) {
                    // Only orphaned app-private player folders are listed. Persistent downloads
                    // live outside this directory and are never candidates.
                    collectTemporaryTree(dir, dir, "orphan-torrent:" + dir.getName() + ":",
                        "Sessão temporária órfã", "/torrentplayer/" + dir.getName() + "/",
                        null, false, "", out, 0);
                    continue;
                }
                boolean recentAddonLease = task.fromAddon && task.addonLastAccess > 0
                    && now - task.addonLastAccess < idleMs;
                boolean activeTask = "downloading".equals(task.status) || "metadata".equals(task.status)
                    || "queued".equals(task.status) || task.awaitingSelection;
                boolean inUse = LiveHls.hasActiveSessionForTask(task.id) || recentAddonLease
                    || (!task.fromAddon && activeTask);
                String category = task.fromAddon ? "Torrent temporário do addon"
                    : "Sessão temporária do Torrent Player";
                String why = inUse
                    ? (LiveHls.hasActiveSessionForTask(task.id)
                        ? "Em uso pelo FFmpeg/HLS; saia da reprodução antes de excluir."
                        : (recentAddonLease
                            ? "A sessão do addon ainda está dentro do prazo de atividade."
                            : "O torrent ainda está ativo. Pause ou encerre a sessão antes de excluir."))
                    : "Sessão parada; este arquivo pode ser excluído individualmente.";
                collectTemporaryTree(dir, dir, "torrent:" + task.id + ":",
                    category, "/torrentplayer/" + task.id + "/",
                    task.id, inUse, why, out, 0);
            }
        }

        // HLS cache is app-private and isolated by session ID. Active FFmpeg/player sessions
        // are visible but protected; old session directories can be cleaned file by file.
        File hlsRoot = new File(ctx.getCacheDir(), "hls");
        File[] hlsDirs = hlsRoot.listFiles();
        if (hlsDirs != null) {
            for (File dir : hlsDirs) {
                if (!dir.isDirectory()) continue;
                boolean inUse = LiveHls.isSessionDirectoryActive(dir);
                collectTemporaryTree(dir, dir, "hls:" + dir.getName() + ":",
                    inUse ? "Cache HLS em uso" : "Cache HLS antigo",
                    "/cache/hls/" + dir.getName() + "/",
                    null, inUse,
                    inUse ? "FFmpeg/player ainda está usando esta sessão HLS."
                        : "Sessão HLS sem processo ativo; arquivos podem ser excluídos.",
                    out, 0);
            }
        }

        // Internal .torrent metadata with no surviving task reference is disposable.
        // Shared metadata used by normal Download Station tasks is deliberately excluded.
        File metadataRoot = new File(ctx.getFilesDir(), "torrents");
        File[] metadataFiles = metadataRoot.listFiles();
        if (metadataFiles != null) {
            for (File file : metadataFiles) {
                if (!file.isFile() || !file.getName().endsWith(".torrent")) continue;
                String hash = file.getName().substring(0, file.getName().length() - 8)
                    .toLowerCase(Locale.ROOT);
                if (referencedHashes.contains(hash)) continue;
                TemporaryFileCandidate item = new TemporaryFileCandidate();
                item.id = "metadata:" + file.getName();
                item.category = "Metadado órfão de torrent";
                item.name = file.getName();
                item.location = "/files/torrents/" + file.getName();
                item.file = file;
                item.root = metadataRoot;
                item.size = file.length();
                item.modifiedAt = file.lastModified();
                item.deletable = true;
                item.blockedReason = "Nenhuma tarefa ativa referencia este metadado.";
                out.add(item);
            }
        }

        Collections.sort(out, new Comparator<TemporaryFileCandidate>() {
            @Override public int compare(TemporaryFileCandidate a, TemporaryFileCandidate b) {
                int c = a.category.compareToIgnoreCase(b.category);
                if (c != 0) return c;
                return a.location.compareToIgnoreCase(b.location);
            }
        });
        return out;
    }

    private void collectTemporaryTree(File root, File current, String idPrefix,
            String category, String locationPrefix, String taskId,
            boolean inUse, String reason, List<TemporaryFileCandidate> out, int depth) {
        if (out.size() >= 10000 || depth > 24) return;
        File[] children = current.listFiles();
        if (children == null) return;
        String rootPath;
        try { rootPath = root.getCanonicalPath(); }
        catch (IOException e) { return; }
        for (File child : children) {
            if (out.size() >= 10000) return;
            try {
                String childPath = child.getCanonicalPath();
                if (!childPath.startsWith(rootPath + File.separator)) continue;
                if (child.isDirectory()) {
                    collectTemporaryTree(root, child, idPrefix, category, locationPrefix,
                        taskId, inUse, reason, out, depth + 1);
                } else if (child.isFile()) {
                    String relative = childPath.substring(rootPath.length() + 1);
                    TemporaryFileCandidate item = new TemporaryFileCandidate();
                    item.id = idPrefix + relative;
                    item.category = category;
                    item.name = child.getName();
                    item.location = locationPrefix + relative;
                    item.taskId = taskId;
                    item.file = child;
                    item.root = root;
                    item.size = child.length();
                    item.modifiedAt = child.lastModified();
                    item.deletable = !inUse;
                    item.blockedReason = reason;
                    out.add(item);
                }
            } catch (IOException ignored) { }
        }
    }

    private void storageTempList(HttpServer.Response res) throws IOException {
        List<TemporaryFileCandidate> files = collectTemporaryStorageCandidates();
        JSONArray items = new JSONArray();
        long totalBytes = 0, deletableBytes = 0;
        int deletable = 0, protectedCount = 0;
        for (TemporaryFileCandidate item : files) {
            JSONObject row = new JSONObject();
            put(row, "id", item.id);
            put(row, "category", item.category);
            put(row, "name", item.name);
            put(row, "location", item.location);
            put(row, "size", item.size);
            put(row, "modifiedAt", item.modifiedAt);
            put(row, "deletable", item.deletable);
            put(row, "reason", item.blockedReason);
            items.put(row);
            totalBytes += item.size;
            if (item.deletable) { deletable++; deletableBytes += item.size; }
            else protectedCount++;
        }
        JSONObject out = new JSONObject();
        put(out, "items", items);
        put(out, "count", files.size());
        put(out, "deletableCount", deletable);
        put(out, "protectedCount", protectedCount);
        put(out, "totalBytes", totalBytes);
        put(out, "deletableBytes", deletableBytes);
        put(out, "truncated", files.size() >= 10000);
        res.header("Cache-Control", "no-store");
        res.json(200, out.toString());
    }

    private void storageTempDelete(HttpServer.Request req, HttpServer.Response res) throws IOException {
        if (!"POST".equals(req.method)) {
            res.error(405, "method not allowed");
            return;
        }
        JSONObject body;
        try { body = new JSONObject(req.bodyString(262144)); }
        catch (Exception e) { res.error(400, "bad request"); return; }
        JSONArray requested = body.optJSONArray("ids");
        if (requested == null || requested.length() == 0 || requested.length() > 5000) {
            res.error(400, "select at least one file (maximum 5000)");
            return;
        }

        List<TemporaryFileCandidate> current = collectTemporaryStorageCandidates();
        Map<String, TemporaryFileCandidate> byId = new HashMap<>();
        for (TemporaryFileCandidate item : current) byId.put(item.id, item);
        Set<String> selected = new HashSet<>();
        Set<String> taskIds = new HashSet<>();
        int blocked = 0;
        for (int i = 0; i < requested.length(); i++) {
            String id = requested.optString(i, "");
            if (id.isEmpty() || !selected.add(id)) continue;
            TemporaryFileCandidate item = byId.get(id);
            if (item == null || !item.deletable) { blocked++; continue; }
            if (item.taskId != null) taskIds.add(item.taskId);
        }

        DownloadManager dm = DownloadManager.get(ctx);
        Set<String> stoppedTasks = new HashSet<>();
        for (String taskId : taskIds) {
            // Stop HLS without invoking its automatic whole-folder deletion. This lets the user
            // remove just the selected torrent payload files and keep other files for review.
            LiveHls.stopForTaskPreserveTorrent(taskId);
            if (LiveHls.hasActiveSessionForTask(taskId)) { blocked++; continue; }
            DownloadManager.Task task = dm.getTask(taskId);
            if (task != null && task.ephemeral) dm.remove(taskId, false);
            stoppedTasks.add(taskId);
        }

        int deleted = 0;
        long freedBytes = 0;
        for (String id : selected) {
            TemporaryFileCandidate item = byId.get(id);
            if (item == null || !item.deletable) continue;
            if (item.taskId != null && !stoppedTasks.contains(item.taskId)) continue;
            try {
                String rootPath = item.root.getCanonicalPath();
                String filePath = item.file.getCanonicalPath();
                if (!filePath.startsWith(rootPath + File.separator) || !item.file.isFile()) continue;
                long size = item.file.length();
                if (item.file.delete()) {
                    deleted++;
                    freedBytes += size;
                    File parent = item.file.getParentFile();
                    while (parent != null && !parent.getAbsolutePath().equals(item.root.getAbsolutePath())) {
                        File[] remaining = parent.listFiles();
                        if (remaining == null || remaining.length != 0 || !parent.delete()) break;
                        parent = parent.getParentFile();
                    }
                }
            } catch (IOException ignored) { }
        }
        JSONObject out = new JSONObject();
        put(out, "ok", true);
        put(out, "deleted", deleted);
        put(out, "blocked", blocked);
        put(out, "freedBytes", freedBytes);
        put(out, "stoppedTorrentSessions", stoppedTasks.size());
        res.json(200, out.toString());
    }

    /** Clears the scraper cache. */
    private void addonClearCache(HttpServer.Request req, HttpServer.Response res) throws IOException {
        scraperCache.clear();
        res.json(200, "{\"ok\":true}");
    }

    /**
     * Enter the stream handler through the original .m3u8 path. The old intermediate
     * /stream redirect was understood by Nuvio's validator but was not proven to be
     * followed by webOS's native HLS pipeline.
     */

    private static final class ActiveAddonHlsMatch {
        final String sourceKey;
        final LiveHls.Session session;
        ActiveAddonHlsMatch(String sourceKey, LiveHls.Session session) {
            this.sourceKey = sourceKey;
            this.session = session;
        }
    }

    private ActiveAddonHlsMatch findActiveAddonHlsSession(String hash, int wantedIndex) {
        if (hash == null || hash.isEmpty()) return null;
        String prefix = hash.toLowerCase(Locale.ROOT) + ":";
        ActiveAddonHlsMatch best = null;
        synchronized (addonHlsSessionsBySource) {
            for (Map.Entry<String, String> entry : addonHlsSessionsBySource.entrySet()) {
                String sourceKey = entry.getKey();
                if (!sourceKey.startsWith(prefix)) continue;
                int fileIndex;
                try { fileIndex = Integer.parseInt(sourceKey.substring(prefix.length())); }
                catch (Exception ignored) { continue; }
                if (wantedIndex >= 0 && fileIndex != wantedIndex) continue;
                LiveHls.Session candidate = LiveHls.get(entry.getValue());
                if (candidate == null || !candidate.processAlive() || candidate.ref == null) {
                    addonHlsSessionsBySource.remove(sourceKey, entry.getValue());
                    continue;
                }
                if (best == null || candidate.lastAccess > best.session.lastAccess) {
                    best = new ActiveAddonHlsMatch(sourceKey, candidate);
                }
            }
        }
        return best;
    }

    private void setAddonRequestStage(String stage) {
        Long requestId = addonRequestContext.get();
        if (requestId == null || requestId.longValue() != lastAddonRequestId) return;
        lastAddonRequestStage = stage == null ? "" : stage;
        lastAddonRequestStageAt = System.currentTimeMillis();
    }

    /** Reuses a live FFmpeg/HLS session before querying metadata or changing file priorities. */
    private boolean reuseActiveAddonHls(HttpServer.Request req, HttpServer.Response res,
                                        String hash) throws IOException {
        int wantedIndex = -1;
        try { wantedIndex = Integer.parseInt(req.param("i")); } catch (Exception ignored) { }
        ActiveAddonHlsMatch match = findActiveAddonHlsSession(hash, wantedIndex);
        if (match == null) return false;
        LiveHls.Session session = match.session;
        DownloadManager.StreamRef stream = session.ref;
        if (stream == null || session.source == null) return false;

        setAddonRequestStage("Reutilizando sessão HLS ativa do mesmo torrent");
        lastAddonHlsSessionId = session.id;
        lastAddonFile = session.source.getName();
        lastAddonMediaType = session.source.getName();
        lastAddonConversion = true;
        lastAddonDeliveryMode = "hls_progressivo";
        lastAddonTaskStatus = stream.status();
        lastAddonFileBytes = stream.downloaded();
        lastAddonContiguousBytes = stream.contiguous();
        lastAddonSourceExists = session.source.isFile();
        lastAddonSourceLength = stream.size();
        lastAddonStatus = "Reutilizando sessão HLS ativa do mesmo torrent";
        lastAddonError = "";
        stream.touch();
        addonRequestHasHls.set(Boolean.TRUE);
        addonHlsServePlaylist(req, res, session.source, stream, match.sourceKey);
        return true;
    }

    private long addAddonRequestBytes(long count) {
        AtomicLong local = addonRequestBytes.get();
        long value = local != null ? local.addAndGet(count) : addonBytesSentThisRequest.addAndGet(count);
        addonBytesSentThisRequest.set(value);
        return value;
    }

    private void addonPlay(HttpServer.Request req, HttpServer.Response res, String key) throws IOException {
        // HLS URL: keep the existing progressive path and its session semantics unchanged.
        addonStreamFile(req, res, key, false);
    }

    private void addonDirectFile(HttpServer.Request req, HttpServer.Response res, String key) throws IOException {
        // URI URL: this route is only advertised after the selected torrent file is complete.
        addonStreamFile(req, res, key, true);
    }

    /** Nuvio 2.0.8 probes candidates with GET Range: bytes=0-63 (or HEAD on some clients). */
    private static boolean isAddonSourceProbeRequest(HttpServer.Request req) {
        if (req == null) return false;
        if ("HEAD".equalsIgnoreCase(req.method)) return true;
        String range = req.header("range");
        return "GET".equalsIgnoreCase(req.method)
            && range != null && "bytes=0-63".equalsIgnoreCase(range.trim());
    }

    /** Mint a short-lived marker that follows the /play redirect through Nuvio's resolver. */
    private String newAddonProbeToken() {
        long now = System.currentTimeMillis();
        if (addonProbeTokens.size() > 256) {
            for (Map.Entry<String, Long> entry : addonProbeTokens.entrySet()) {
                Long expires = entry.getValue();
                if (expires == null || expires.longValue() < now) {
                    addonProbeTokens.remove(entry.getKey(), expires);
                }
            }
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        addonProbeTokens.put(token, now + 60_000L);
        return token;
    }

    /**
     * Only a one-use token from /play can turn HEAD/Range into a synthetic preflight.
     * Consuming the token on the first request means a later real player Range request
     * reaches the media endpoint normally instead of receiving fake probe bytes.
     */
    private boolean addonSourceProbe(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String token = req == null ? null : req.param("probe");
        if (token == null || token.isEmpty()) return false;
        Long expires = addonProbeTokens.remove(token);
        if (expires == null || expires.longValue() < System.currentTimeMillis()
                || !isAddonSourceProbeRequest(req)) return false;

        addonProbeRequests.incrementAndGet();
        lastAddonProbeAt = System.currentTimeMillis();
        byte[] body = "NEXSHARE-PROBE".getBytes(StandardCharsets.US_ASCII);
        res.header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
        res.header("Accept-Ranges", "bytes");
        res.header("X-NexShare-Probe", "1");
        res.header("Access-Control-Allow-Origin", "*");
        if ("HEAD".equalsIgnoreCase(req.method)) {
            res.begin(200, "application/octet-stream", body.length);
        } else {
            res.header("Content-Range", "bytes 0-" + (body.length - 1) + "/" + body.length);
            res.bytes(206, "application/octet-stream", body);
        }
        return true;
    }

    /**
     * Resolves one addon stream after the player has connected. For MKV/AVI/TS we hand out the
     * live fragmented-MP4 endpoint: libmpv then does not have to seek a half-downloaded
     * Matroska file, which is where Nuvio was falling back to libmpv and failing. MP4/WebM stay
     * on /api/file so they keep real byte-range seeking.
     */
    private void addonStreamFile(HttpServer.Request req, HttpServer.Response res, String key) throws IOException {
        addonStreamFile(req, res, key, false);
    }

    private void addonStreamFile(HttpServer.Request req, HttpServer.Response res, String key,
                                 boolean directOnly) throws IOException {
        if (addonSourceProbe(req, res)) return;

        final long arrivedAt = System.currentTimeMillis();
        final long requestId = addonRequestSequence.incrementAndGet();
        lastAddonRequestId = requestId;
        lastAddonRequestStartedAt = arrivedAt;
        lastAddonRequestAt = arrivedAt;
        lastAddonRequestStageAt = arrivedAt;
        lastAddonRequestStage = "Pedido recebido; aguardando processamento";
        lastAddonRequestInFlight = true;

        activeAddonStreams.incrementAndGet();
        String hash = req.param("h");
        hash = hash == null ? "" : hash.toLowerCase(Locale.ROOT);
        try {
            addonRequestContext.set(requestId);
            addonRequestBytes.set(new AtomicLong());
            addonRequestHasHls.set(Boolean.FALSE);

            String ua = req.header("user-agent");
            if (ua == null) ua = "";
            String lowerUa = ua.toLowerCase(Locale.ROOT);
            addonPlayRequests.incrementAndGet();
            lastAddonPlayRequestAt = arrivedAt;
            lastAddonPlayMethod = req.method == null ? "" : req.method;
            lastAddonPlayUserAgent = ua.length() > 256 ? ua.substring(0, 256) : ua;
            String range = req.header("range");
            lastAddonPlayRange = range == null ? "" : range;
            if (lowerUa.contains("nuvio/")) addonPlayNuvioRequests.incrementAndGet();
            if (lowerUa.contains("gstreamer")) addonPlayGstreamerRequests.incrementAndGet();

            if (requestId == lastAddonRequestId) {
                lastAddonHash = hash;
                lastAddonFile = "";
                lastAddonError = "";
                lastAddonTaskStatus = "";
                lastAddonMediaType = "";
                lastAddonConversion = false;
                lastAddonDeliveryMode = "";
                lastAddonTorrentComplete = false;
                lastAddonTorrentBytes = 0;
                lastAddonFileBytes = 0;
                lastAddonContiguousBytes = 0;
                lastAddonSourceLength = 0;
                lastAddonSourceExists = false;
                addonBytesSentThisRequest.set(0);
                lastAddonStatus = "Pedido de reprodução recebido do Nuvio";
            }

            // A direct URI must never reuse an HLS session: webOS selected a different
            // transport for this URL. HLS requests keep the old reuse path unchanged.
            boolean handled = !directOnly && reuseActiveAddonHls(req, res, hash);
            if (!handled) {
                setAddonRequestStage("Aguardando processamento seguro do torrent");
                synchronized (addonPlaybackResolutionLock) {
                    if (!directOnly) handled = reuseActiveAddonHls(req, res, hash);
                    if (!handled) {
                        setAddonRequestStage(directOnly
                            ? "Verificando arquivo completo para HTTP Range"
                            : "Resolvendo torrent e arquivo selecionado");
                        if (directOnly) addonDirectFileInternal(req, res);
                        else addonStreamFileInternal(req, res, key);
                    }
                }
            }

            AtomicLong localBytes = addonRequestBytes.get();
            long sent = localBytes == null ? 0L : localBytes.get();
            if (requestId == lastAddonRequestId) {
                addonBytesSentThisRequest.set(sent);
                boolean hlsStarted = Boolean.TRUE.equals(addonRequestHasHls.get());
                if (sent > 0) {
                    lastAddonStatus = "NexShare enviou " + sent + " bytes de vídeo nesta requisição";
                    lastAddonError = "";
                } else if (!hlsStarted && lastAddonError.isEmpty()) {
                    lastAddonStatus = "Pedido chegou ao NexShare, mas 0 bytes de vídeo foram enviados";
                    lastAddonError = lastAddonConversion
                        ? ("FFmpeg: " + LiveRemux.lastState()
                            + (LiveRemux.lastError().isEmpty() ? "" : " — " + LiveRemux.lastError()))
                        : "A resposta terminou antes de enviar dados de vídeo";
                }
            }
        } catch (IOException e) {
            if (requestId == lastAddonRequestId) {
                lastAddonError = e.getMessage() == null ? e.toString() : e.getMessage();
                lastAddonStatus = "Falha ao entregar o stream";
                setAddonRequestStage("Falha: " + lastAddonError);
            }
            throw e;
        } finally {
            activeAddonStreams.decrementAndGet();
            if (requestId == lastAddonRequestId) {
                lastAddonRequestEndedAt = System.currentTimeMillis();
                lastAddonRequestInFlight = false;
                setAddonRequestStage("Resposta da requisição concluída");
            }
            addonRequestContext.remove();
            addonRequestBytes.remove();
            addonRequestHasHls.remove();
        }
    }

    /**
     * Advertise an original-file URI only when the exact selected torrent file is
     * complete, contiguous and has the expected on-disk length.
     */
    private boolean addonCompletedOriginalAvailable(String hash, int fileIndex) {
        if (hash == null || !hash.matches("(?i)^[0-9a-f]{40,64}$") || fileIndex < 0) return false;
        try {
            DownloadManager dm = DownloadManager.get(ctx);
            DownloadManager.Task task = dm.findByHash(hash);
            if (task == null) return false;
            TorrentEngine engine = dm.torrentEngine();
            if (engine == null) return false;
            List<JSONObject> files = engine.listFiles(task);
            if (fileIndex >= files.size()) return false;
            JSONObject entry = files.get(fileIndex);
            String relativePath = entry.optString("path", "");
            if (!TorrentEngine.isVideo(relativePath)
                    || !AddonDeliveryPolicy.isSupportedCompleteContainer(relativePath)) return false;
            String fullPath = entry.optString("fullPath", "");
            if (fullPath.isEmpty()) fullPath = new File(task.dest, relativePath).getAbsolutePath();
            File source = new File(fullPath);
            DownloadManager.StreamRef stream = dm.streamRef(task, fileIndex);
            if (stream == null) return false;
            boolean complete;
            try { complete = stream.complete(); }
            catch (Throwable ignored) { return false; }
            if (!AddonDeliveryPolicy.shouldAdvertiseDirect(relativePath, fileIndex, complete,
                    source.isFile(), source.isFile() ? source.length() : 0L, stream.size())) return false;
            stream.touch();
            return true;
        } catch (Throwable e) {
            Log.w("NexShare-Direct", "Não foi possível verificar cópia completa: " + e.getMessage());
            return false;
        }
    }

    /** Serves a previously advertised complete-file URI. Never falls back to HLS here. */
    private void addonDirectFileInternal(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String hash = req.param("h");
        if (hash == null || !hash.matches("(?i)^[0-9a-f]{40,64}$")) {
            lastAddonStatus = "InfoHash inválido na rota de arquivo original";
            lastAddonError = "hash inválido";
            res.error(400, lastAddonError);
            return;
        }
        int index = -1;
        try { index = Integer.parseInt(req.param("i")); } catch (Exception ignored) { }
        if (index < 0) {
            lastAddonStatus = "Índice de arquivo ausente na rota direta";
            lastAddonError = "file index obrigatório para arquivo original";
            res.error(400, lastAddonError);
            return;
        }
        DownloadManager dm = DownloadManager.get(ctx);
        DownloadManager.Task task = dm.findByHash(hash);
        if (task == null) {
            lastAddonStatus = "A cópia completa não está mais disponível";
            lastAddonError = "torrent completo removido antes da abertura; atualize as fontes para usar HLS";
            res.header("Retry-After", "2");
            res.error(503, lastAddonError);
            return;
        }
        TorrentEngine engine = dm.torrentEngine();
        if (engine == null) {
            lastAddonStatus = "Motor de torrent indisponível para validar arquivo completo";
            lastAddonError = "torrent engine unavailable";
            res.error(503, lastAddonError);
            return;
        }
        List<JSONObject> files = engine.listFiles(task);
        if (index >= files.size()) {
            lastAddonStatus = "Arquivo original não corresponde mais ao torrent";
            lastAddonError = "file index fora da lista do torrent";
            res.error(409, lastAddonError);
            return;
        }
        JSONObject entry = files.get(index);
        String relativePath = entry.optString("path", "");
        if (!TorrentEngine.isVideo(relativePath)
                || !AddonDeliveryPolicy.isSupportedCompleteContainer(relativePath)) {
            lastAddonStatus = "Formato não autorizado para entrega direta";
            lastAddonError = "somente MKV e TS completos usam a rota HTTP Range";
            res.error(415, lastAddonError);
            return;
        }
        String fullPath = entry.optString("fullPath", "");
        if (fullPath.isEmpty()) fullPath = new File(task.dest, relativePath).getAbsolutePath();
        File source = new File(fullPath);
        DownloadManager.StreamRef stream = dm.streamRef(task, index);
        if (stream == null) {
            lastAddonStatus = "Arquivo não associado com segurança ao torrent";
            lastAddonError = "não foi possível criar referência exclusiva ao arquivo";
            res.error(503, lastAddonError);
            return;
        }
        boolean complete;
        try { complete = stream.complete(); }
        catch (Throwable e) { complete = false; }
        if (!AddonDeliveryPolicy.shouldAdvertiseDirect(relativePath, index, complete,
                source.isFile(), source.isFile() ? source.length() : 0L, stream.size())) {
            lastAddonStatus = "Arquivo original deixou de estar completo";
            lastAddonError = "a verificação contígua ou o tamanho em disco não confirma 100%; escolha a fonte HLS";
            res.header("Retry-After", "2");
            res.error(503, lastAddonError);
            return;
        }

        stream.touch();
        lastAddonHash = hash.toLowerCase(Locale.ROOT);
        lastAddonFile = relativePath;
        lastAddonMediaType = relativePath;
        lastAddonTaskStatus = task.status == null ? "" : task.status;
        lastAddonSourceExists = true;
        lastAddonSourceLength = source.length();
        lastAddonFileBytes = stream.downloaded();
        lastAddonContiguousBytes = stream.contiguous();
        lastAddonTorrentBytes = task.done;
        lastAddonConversion = false;
        lastAddonDeliveryMode = "arquivo_original_http_range";
        lastAddonTorrentComplete = true;
        lastAddonStatus = "Torrent 100% verificado; entregando arquivo original por HTTP Range";
        lastAddonError = "";
        setAddonRequestStage("Enviando arquivo original completo; FFmpeg/HLS não é necessário");
        file(req, res, source, stream);
    }

    private void addonStreamFileInternal(HttpServer.Request req, HttpServer.Response res, String key) throws IOException {
        String hash = req.param("h");
        if (hash == null || !hash.matches("(?i)^[0-9a-f]{40,64}$")) {
            lastAddonStatus = "InfoHash inválido recebido da TV";
            lastAddonError = "hash inválido";
            res.error(400, "hash inválido");
            return;
        }
        hash = hash.toLowerCase(Locale.ROOT);
        setAddonRequestStage("Validando InfoHash e arquivo solicitado");
        int want = -1;
        try { want = Integer.parseInt(req.param("i")); } catch (Exception ignored) { }

        setAddonRequestStage("Localizando tarefa do torrent");
        DownloadManager dm = DownloadManager.get(ctx);
        DownloadManager.Task task = dm.findByHash(hash);
        if (task == null) {
            // Playback-only torrents are isolated and ephemeral. The task is put in
            // metadata-only mode before libtorrent receives the magnet.
            setAddonRequestStage("Criando tarefa temporária do addon");
            task = dm.addAddonTorrent(addonMagnet(req, hash));
            dm.save();
        } else if ("paused".equals(task.status) && dm.torrentEngine() != null
                && dm.torrentEngine().listFiles(task).isEmpty()) {
            dm.resume(task.id);
        }

        TorrentEngine engine = dm.torrentEngine();
        if (engine == null) {
            lastAddonStatus = "Motor de torrent indisponível";
            lastAddonError = "torrent engine unavailable";
            res.error(503, lastAddonError);
            return;
        }

        setAddonRequestStage("Anexando trackers e consultando metadados");
        List<String> requestedTrackers = addonTrackerUrls(req);
        engine.ensureTrackers(task, requestedTrackers);
        if (task.fromAddon && task.selected == null && engine.listFiles(task).isEmpty()) {
            task.awaitingSelection = true;
            task.status = "metadata";
            engine.prepareMetadata(task);
            dm.save();
        }

        lastAddonTaskStatus = task.status == null ? "" : task.status;
        lastAddonTorrentBytes = task.done;
        lastAddonStatus = "Buscando metadados do torrent no swarm";
        // Stay below Nuvio's short source-request timeout. The player already has its /play
        // URL; another request may retry metadata discovery if the swarm is slow.
        int timeoutMs = Math.min(7_000, Math.max(5_000, Settings.addonMetadataTimeoutMs(ctx)));
        long deadline = System.currentTimeMillis() + timeoutMs;
        long nextRefresh = 0;
        setAddonRequestStage("Listando arquivos do torrent");
        List<JSONObject> files = engine.listFiles(task);
        while (files.isEmpty() && System.currentTimeMillis() < deadline) {
            long now = System.currentTimeMillis();
            if (now >= nextRefresh) {
                dm.list();
                lastAddonTaskStatus = task.status == null ? "" : task.status;
                lastAddonTorrentBytes = task.done;
                nextRefresh = now + 1000L;
            }
            try { Thread.sleep(250L); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            files = engine.listFiles(task);
        }
        if (files.isEmpty()) {
            setAddonRequestStage("Aguardando metadados do swarm");
            dm.list();
            lastAddonTaskStatus = task.status == null ? "" : task.status;
            lastAddonTorrentBytes = task.done;
            int attachedTrackers = engine.trackerCount(task);
            lastAddonStatus = "Torrent recebido, mas os metadados não chegaram";
            lastAddonError = "metadados não chegaram em " + timeoutMs + " ms"
                + " (peers=" + task.peers + ", seeds=" + task.seeds
                + ", trackers_attached=" + attachedTrackers
                + ", trackers_requested=" + requestedTrackers.size()
                + ", status=" + task.status
                + (task.error == null || task.error.isEmpty() ? "" : ", task_error=" + task.error) + ")";
            res.header("Retry-After", "2");
            res.error(503, lastAddonError);
            return;
        }

        setAddonRequestStage("Selecionando arquivo de vídeo");
        int index = -1;
        if (want >= 0 && want < files.size()
                && TorrentEngine.isVideo(files.get(want).optString("path", ""))) {
            index = want;
        }
        if (index < 0) index = engine.pickBestFile(task);
        if (index < 0 || index >= files.size()) {
            lastAddonStatus = "Torrent recebido, mas nenhum vídeo foi encontrado";
            lastAddonError = "nenhum vídeo encontrado no torrent";
            res.error(404, lastAddonError);
            return;
        }

        // prioritizeFile(..., confirm=true) selects the one addon file and applies
        // native file/piece priorities atomically. Calling setSelection() here first
        // would run prioritizeFiles() twice and recreate the native part-file state.
        setAddonRequestStage("Aplicando prioridade ao arquivo selecionado");
        engine.prioritizeFile(task, index, task.fromAddon || task.awaitingSelection);
        dm.resume(task.id);
        dm.save();

        String relativePath = files.get(index).optString("path", "");
        String fullPath = files.get(index).optString("fullPath", "");
        if (fullPath.isEmpty()) fullPath = new File(task.dest, relativePath).getAbsolutePath();
        if (task.name == null || task.name.trim().isEmpty()
                || "magnet".equalsIgnoreCase(task.name)) {
            String displayName = new File(relativePath).getName();
            if (!displayName.isEmpty()) task.name = displayName;
        }
        dm.save();

        File source = new File(fullPath);
        // Use the exact selected torrent and metainfo index. Do not infer ownership by path.
        setAddonRequestStage("Criando referência segura ao arquivo torrent");
        DownloadManager.StreamRef stream = dm.streamRef(task, index);
        lastAddonSourceExists = source.isFile();
        lastAddonSourceLength = source.isFile() ? source.length() : 0;
        lastAddonFileBytes = stream != null ? stream.downloaded() : 0;
        lastAddonContiguousBytes = stream != null ? stream.contiguous() : 0;
        lastAddonTorrentBytes = task.done;
        lastAddonTaskStatus = task.status == null ? "" : task.status;
        if (stream == null) {
            lastAddonStatus = "Arquivo não associado com segurança ao torrent selecionado";
            lastAddonError = "não foi possível criar referência exclusiva para "
                + hash + " / arquivo " + index + "; transmissão bloqueada para evitar bytes de outro torrent";
            res.error(503, lastAddonError);
            return;
        }

        stream.touch();
        lastAddonFile = relativePath;
        lastAddonMediaType = relativePath;
        boolean convert = addonNeedsConversion(relativePath) && LiveRemux.available(ctx);
        lastAddonConversion = convert;
        if (convert) {
            setAddonRequestStage("Preparando sessão FFmpeg/HLS");
            lastAddonStatus = "Criando sessão HLS; aguardando peças contíguas do torrent";
            addonHlsServePlaylist(req, res, source, stream, hash + ":" + index);
        } else {
            long fileDeadline = System.currentTimeMillis() + 15_000L;
            while (!source.isFile() && System.currentTimeMillis() < fileDeadline) {
                try { Thread.sleep(150L); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (!source.isFile()) {
                lastAddonStatus = "Arquivo ainda não foi criado pelo libtorrent";
                lastAddonError = "arquivo selecionado ainda não existe no disco; torrent="
                    + task.status + ", peers=" + task.peers + ", seeds=" + task.seeds;
                res.header("Retry-After", "2");
                res.error(503, lastAddonError);
                return;
            }
            lastAddonStatus = "Enviando arquivo com espera por peças contíguas";
            file(req, res, source, stream);
        }
    }

    /** Reuses one HLS process per torrent file, then redirects to its stable playlist URL. */
    /**
     * Serves the HLS manifest directly from the original /play/index.m3u8 URL.
     * The LG media pipeline must not depend on following an addon-to-API 302.
     */
    private void addonHlsServePlaylist(HttpServer.Request req, HttpServer.Response res,
                                       File source, DownloadManager.StreamRef ref,
                                       String sourceKey) throws IOException {
        addonRequestHasHls.set(Boolean.TRUE);
        setAddonRequestStage("Iniciando ou reutilizando processo FFmpeg");
        LiveHls.Session session;
        try {
            synchronized (addonHlsSessionsBySource) {
                String existingId = addonHlsSessionsBySource.get(sourceKey);
                session = LiveHls.get(existingId);
                if (session == null || !session.processAlive()) {
                    session = LiveHls.startAddonAsync(ctx, source, ref, false);
                    addonHlsSessionsBySource.put(sourceKey, session.id);
                }
                if (addonHlsSessionsBySource.size() > 128) {
                    for (Map.Entry<String, String> entry : addonHlsSessionsBySource.entrySet()) {
                        if (entry.getKey().equals(sourceKey)) continue;
                        LiveHls.Session old = LiveHls.get(entry.getValue());
                        if (old == null || !old.processAlive()) {
                            addonHlsSessionsBySource.remove(entry.getKey(), entry.getValue());
                        }
                        if (addonHlsSessionsBySource.size() <= 128) break;
                    }
                }
            }
        } catch (Throwable e) {
            lastAddonStatus = "Falha ao iniciar HLS";
            lastAddonError = e.getMessage() == null ? e.toString() : e.getMessage();
            res.error(503, "HLS indisponível: " + lastAddonError);
            return;
        }

        lastAddonHlsSessionId = session.id;
        lastAddonDeliveryMode = "hls_progressivo";
        setAddonRequestStage("Aguardando o primeiro segmento HLS");
        lastAddonFileBytes = ref.downloaded();
        lastAddonContiguousBytes = ref.contiguous();
        lastAddonSourceExists = source.isFile();
        lastAddonSourceLength = source.isFile() ? source.length() : 0;
        lastAddonStatus = "Sessão HLS iniciada; preparando playlist direta";
        lastAddonError = "";

        // Record the request against the original .m3u8 route. This User-Agent is
        // the client actually reading the manifest (not a historical play counter).
        beginHlsRequest(req, "index.m3u8");
        session.notePlaylistRequest();
        session.touch();
        ref.touch();

        long startupStartedAt = System.currentTimeMillis();
        long startupDeadline = startupStartedAt + 13_500L;
        // Try keyframe-aligned TS segments first. Older webOS/GStreamer builds can
        // stall on segments cut in the middle of a GOP, but some long-GOP files need
        // split_by_time to produce their first segment before Nuvio's startup timeout.
        long keyframeDeadline = startupStartedAt + 2_600L;
        String playlist = LiveHls.playlistText(session);
        while (playlist == null && session.processAlive()
                && System.currentTimeMillis() < keyframeDeadline) {
            try { Thread.sleep(150L); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            playlist = LiveHls.playlistText(session);
        }

        if (playlist == null && session.processAlive() && !session.splitByTime) {
            setAddonRequestStage("Tentando fallback HLS para fonte com GOP longo");
            synchronized (addonHlsSessionsBySource) {
                String currentId = addonHlsSessionsBySource.get(sourceKey);
                LiveHls.Session current = LiveHls.get(currentId);
                if (current != null && current.processAlive() && current != session) {
                    session = current;
                }
                if (session.processAlive() && !session.splitByTime) {
                    LiveHls.stopForRetry(session.id);
                    session = LiveHls.startAddonAsync(ctx, source, ref, true);
                    addonHlsSessionsBySource.put(sourceKey, session.id);
                    session.notePlaylistRequest();
                    session.touch();
                    ref.touch();
                }
            }
            lastAddonHlsSessionId = session.id;
            playlist = LiveHls.playlistText(session);
            while (playlist == null && session.processAlive()
                    && System.currentTimeMillis() < startupDeadline) {
                try { Thread.sleep(150L); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                playlist = LiveHls.playlistText(session);
            }
        } else {
            while (playlist == null && session.processAlive()
                    && System.currentTimeMillis() < startupDeadline) {
                try { Thread.sleep(150L); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                playlist = LiveHls.playlistText(session);
            }
        }
        lastHlsStartupWaitMs = System.currentTimeMillis() - startupStartedAt;
        if (playlist == null) {
            if (!session.processAlive()) {
                String detail = session.errorTail();
                lastAddonStatus = "FFmpeg encerrou antes do primeiro segmento HLS";
                lastAddonError = detail.isEmpty() ? "FFmpeg encerrou antes do primeiro segmento" : detail;
                setAddonRequestStage("Falha: FFmpeg encerrou antes do primeiro segmento");
                completeHlsRequest(502, "ffmpeg_exited_before_first_segment");
                res.error(502, "FFmpeg encerrou antes do primeiro segmento"
                    + (detail.isEmpty() ? "" : ": " + detail));
            } else {
                lastAddonStatus = "Primeiro segmento HLS não ficou pronto no prazo";
                lastAddonError = "timeout aguardando primeiro segmento HLS após "
                    + lastHlsStartupWaitMs + " ms";
                setAddonRequestStage("Falha: primeiro segmento HLS não ficou pronto no prazo");
                res.header("Retry-After", "1");
                res.header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
                completeHlsRequest(503, "playlist_first_segment_timeout");
                res.error(503, "primeiro segmento HLS não ficou pronto em "
                    + lastHlsStartupWaitMs + " ms");
            }
            return;
        }

        String token = getOrCreateStreamToken();
        String origin = hlsAbsoluteOrigin(req);
        StringBuilder body = new StringBuilder(playlist.length() + 512);
        int segmentUris = 0;
        String firstSegmentUrl = "";
        for (String line : playlist.split("\\n", -1)) {
            String trimmed = line.trim();
            if (isHlsSegmentName(trimmed)) {
                StringBuilder segmentUrl = new StringBuilder(origin)
                    .append("/api/hls/").append(trimmed)
                    .append("?session=").append(encodeQuery(session.id))
                    .append("&token=").append(encodeQuery(token))
                    .append("&addon=1");
                String absoluteUrl = segmentUrl.toString();
                if (firstSegmentUrl.isEmpty()) firstSegmentUrl = absoluteUrl;
                body.append(absoluteUrl);
                segmentUris++;
            } else {
                body.append(line);
            }
            body.append((char) 10);
        }

        String playlistBody = body.toString();
        session.notePlaylistManifest(playlistBody);
        lastHlsPlaylistBytes = playlistBody.getBytes(StandardCharsets.UTF_8).length;
        lastHlsPlaylistSegmentCount = segmentUris;
        lastHlsPlaylistFirstSegmentUrl = sanitizeHlsPlaylist(firstSegmentUrl);
        lastHlsPlaylistPreview = sanitizeHlsPlaylist(playlistBody);
        lastHlsPlaylistContentType = "application/vnd.apple.mpegurl";
        lastHlsPlaylistHasHeader = playlistBody.startsWith("#EXTM3U");
        lastHlsPlaylistHasExtInf = playlistBody.contains("#EXTINF:");
        res.header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
        res.header("Access-Control-Allow-Origin", "*");
        completeHlsRequest(200, "addon_direct_playlist_ready");
        lastAddonStatus = "Playlist HLS entregue diretamente em /play/index.m3u8";
        setAddonRequestStage("Playlist entregue; aguardando segmentos solicitados pela LG");

        if ("HEAD".equalsIgnoreCase(req.method)) {
            res.begin(200, "application/vnd.apple.mpegurl",
                playlistBody.getBytes(StandardCharsets.UTF_8).length);
        } else {
            // Deliberately answer 200 here rather than redirecting to /api/hls.
            // Segment URLs remain absolute and continue through the authenticated handler.
            res.text(200, "application/vnd.apple.mpegurl", playlistBody);
        }
    }

    /** Containers for which Nuvio needs the phone-side remux/HLS pipeline. */
    private static boolean addonNeedsConversion(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return !(n.endsWith(".mp4") || n.endsWith(".m4v") || n.endsWith(".webm"));
    }

    /** Diagnostic used by the web setup page: can the phone reach the scraper? */
    private void addonTest(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String id = req.param("id");
        if (id == null || id.isEmpty()) id = "tt0111161";
        id = normalizeAddonId(id);
        String type = id.contains(":") ? "series" : "movie";
        JSONObject o = new JSONObject();
        put(o, "scraper", addonScraperUrl());
        put(o, "id", id);
        long t0 = System.currentTimeMillis();
        try {
            JSONObject body = fetchScraperCached(type, id);
            JSONArray list = body.optJSONArray("streams");
            put(o, "ok", true);
            put(o, "streams", list == null ? 0 : list.length());
            put(o, "cached", true);
        } catch (Exception e) {
            put(o, "ok", false);
            put(o, "error", e.getMessage());
            put(o, "streams", 0);
            put(o, "cached", false);
        }
        put(o, "ms", System.currentTimeMillis() - t0);
        put(o, "manifestPath", "/addon/" + Settings.apiKey(ctx) + "/manifest.json");
        res.json(200, o.toString());
    }

    /** File entries (with stream links) for a debrid task: torrent files or a direct http(s) url. */
    private JSONArray debridFileList(DownloadManager.Task t, TorrentEngine te, String baseUrl, String remoteUrl, String token) {
        JSONArray arr = new JSONArray();
        if ("http".equals(t.type)) {
            JSONObject fi = new JSONObject();
            put(fi, "id", 0);
            put(fi, "name", t.name);
            put(fi, "path", t.name);
            put(fi, "size", t.total);
            put(fi, "done", t.done);
            put(fi, "progress", t.total > 0 ? Math.min(100.0, (t.done * 100.0) / t.total) : 0);
            put(fi, "selected", 1);
            put(fi, "streamUrl", t.url);
            put(fi, "remoteStreamUrl", t.url);
            put(fi, "fullPath", t.url);
            arr.put(fi);
            return arr;
        }
        if (te == null) return arr;
        List<JSONObject> fList = te.listFiles(t);
        File baseDir = new File(t.dest);
        for (int i = 0; i < fList.size(); i++) {
            JSONObject fi = fList.get(i);
            File f = new File(baseDir, fi.optString("path"));
            String fPath = f.getAbsolutePath();
            String encoded = encodeQuery(fPath);
            put(fi, "streamUrl", baseUrl + "/api/file?path=" + encoded + "&token=" + token);
            put(fi, "remoteStreamUrl", remoteUrl != null ? remoteUrl + "/api/file?path=" + encoded + "&token=" + token : null);
            put(fi, "fullPath", fPath);
            arr.put(fi);
        }
        return arr;
    }

    /** True when a boolean flag comes as ?flag=1 on the query or as flag=1 in a form body. */
    private static boolean isOn(HttpServer.Request req, String body, String name) {
        String v = req.param(name);
        if (v == null && body != null) {
            for (String part : body.split("&")) {
                int eq = part.indexOf('=');
                if (eq > 0 && name.equals(part.substring(0, eq).trim())) {
                    v = part.substring(eq + 1).trim();
                    break;
                }
            }
        }
        return v != null && (v.equals("1") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("yes") || v.equals("on"));
    }

    /** Issues a new API key, invalidating every stream/API link shared so far. */
    private void debridRotateKey(HttpServer.Response res) throws IOException {
        String key = Settings.regenerateApiKey(ctx);
        JSONObject o = new JSONObject();
        put(o, "ok", true);
        put(o, "apiKey", key);
        res.json(200, o.toString());
    }

    private void debridPrioritize(HttpServer.Request req, HttpServer.Response res) throws IOException {
        JSONObject body;
        try {
            body = new JSONObject(req.bodyString(4096));
        } catch (Exception e) {
            res.error(400, "bad request");
            return;
        }
        String id = body.optString("id");
        int fileIndex = body.optInt("fileIndex", 0);
        DownloadManager dm = DownloadManager.get(ctx);
        DownloadManager.Task t = dm.getTask(id);
        if (t != null) {
            TorrentEngine te = dm.torrentEngine();
            if (te != null) te.prioritizeFile(t, fileIndex, body.optBoolean("confirm", false));
            dm.resume(t.id);
            dm.save();
        }
        res.json(200, "{\"ok\":true}");
    }

    /**
     * Opens the selected torrent video in an external player installed on the phone (VLC is
     * preferred, with the normal Android chooser as fallback). This is what makes formats the
     * browser cannot decode — MKV/HEVC/AVI/TS — playable while the torrent is still downloading:
     * VLC reads the same local HTTP range stream, and libtorrent fills the pieces on demand.
     */
    private void playerOpen(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String id = req.param("id");
        DownloadManager dm = DownloadManager.get(ctx);
        DownloadManager.Task t = dm.getTask(id);
        if (t == null || !"torrent".equals(t.type)) {
            res.error(404, "torrent não encontrado");
            return;
        }
        TorrentEngine te = dm.torrentEngine();
        if (te == null) {
            res.error(503, "motor de torrent indisponível");
            return;
        }
        List<JSONObject> files = te.listFiles(t);
        int idx = -1;
        try { idx = Integer.parseInt(req.param("index")); } catch (Exception ignored) { }
        if (idx < 0 || idx >= files.size()) idx = te.pickBestFile(t);
        if (idx < 0 || idx >= files.size()) {
            res.error(404, "nenhum vídeo disponível");
            return;
        }
        JSONObject fi = files.get(idx);
        String path = fi.optString("fullPath", "");
        if (path.isEmpty()) {
            res.error(404, "arquivo não encontrado");
            return;
        }
        // Clicking play is the confirmation. It releases the metadata-only hold, selects this
        // file (so the rest of a giant collection is not downloaded) and prioritises its pieces.
        te.prioritizeFile(t, idx, true);
        dm.resume(t.id);
        dm.save();
        File f = new File(path);
        long until = System.currentTimeMillis() + 4000;
        while (!f.isFile() && System.currentTimeMillis() < until) {
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        String url = "http://127.0.0.1:" + ServerService.PORT
            + "/api/file?path=" + encodeQuery(path) + "&token=" + getOrCreateStreamToken();
        String type = mime(f.getName());
        if (!type.startsWith("video/")) type = "video/*";
        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setDataAndType(Uri.parse(url), type);
        view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Intent vlc = new Intent(view);
        vlc.setPackage("org.videolan.vlc");
        String opened = "vlc";
        try {
            ctx.startActivity(vlc);
        } catch (Exception noVlc) {
            opened = "chooser";
            try {
                Intent chooser = Intent.createChooser(view, "Abrir vídeo");
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(chooser);
            } catch (Exception e) {
                res.error(500, "Nenhum player de vídeo instalado no celular");
                return;
            }
        }
        JSONObject o = new JSONObject();
        put(o, "ok", true);
        put(o, "fileIndex", idx);
        put(o, "player", opened);
        res.json(200, o.toString());
    }
}
