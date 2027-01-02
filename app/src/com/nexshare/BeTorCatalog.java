package com.nexshare;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BeTor adapter for Nuvio/Stremio.
 *
 * Normal browsing uses BeTor's already-built static catalogue. Stream lookup uses
 * the indexed /v1/items endpoint. The slower live scraper /v1/search endpoint is
 * only started in a daemon thread when a title has no indexed sources.
 */
final class BeTorCatalog {
    private static final String SITE = "https://catalogo.betor.top";
    private static final String API = "https://v1.betor.top";
    private static final long PAGE_TTL_MS = 8L * 60L * 1000L;
    private static final long SEARCH_COOLDOWN_MS = 15L * 60L * 1000L;
    private static final int MAX_HTML_BYTES = 6 * 1024 * 1024;
    private static final int MAX_JSON_BYTES = 8 * 1024 * 1024;

    private static final Map<String, PageEntry> PAGE_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, String> TITLE_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, JSONObject> META_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Long> SEARCH_STARTED = new ConcurrentHashMap<>();
    private static final Set<String> SEARCH_IN_FLIGHT = ConcurrentHashMap.newKeySet();

    private static final Pattern CATALOG_LINK = Pattern.compile(
        "<a\\b[^>]*class\\s*=\\s*['\"][^'\"]*\\bcatalog-item\\b[^'\"]*['\"][^>]*>.*?</a>",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern FULL_ITEM = Pattern.compile(
        "<div\\b[^>]*class\\s*=\\s*['\"][^'\"]*\\bcatalog-full-item\\b[^'\"]*['\"][^>]*>",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TORRENT_TAG = Pattern.compile(
        "<div\\b(?=[^>]*\\bdata-torrent(?:\\s|=|>))[^>]*>",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TAG = Pattern.compile("<[^>]+>", Pattern.DOTALL);
    private static final Pattern ATTRIBUTE = Pattern.compile(
        "([A-Za-z_:][A-Za-z0-9_:.-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private BeTorCatalog() { }

    static final class Torrent {
        String hash = "";
        String name = "";
        String provider = "BeTor";
        String magnet = "";
        String languages = "";
        long seeds = -1;
        long peers = -1;
        long size = -1;
        int fileIndex = -1;
        final List<String> trackers = new ArrayList<>();
        final List<String> files = new ArrayList<>();
    }

    private static final class PageEntry {
        final String body;
        final long storedAt;
        PageEntry(String body) {
            this.body = body;
            this.storedAt = System.currentTimeMillis();
        }
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String decode(String value) {
        try {
            return java.net.URLDecoder.decode(value == null ? "" : value, "UTF-8");
        } catch (Exception ignored) {
            return value == null ? "" : value;
        }
    }

    private static String fetchText(String address, int connectTimeout, int readTimeout,
                                    int maxBytes, String accept) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(connectTimeout);
        c.setReadTimeout(readTimeout);
        c.setRequestMethod("GET");
        c.setRequestProperty("User-Agent",
            "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36 NexShare-BeTor/1.0");
        c.setRequestProperty("Accept", accept);
        c.setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.5");
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) throw new IOException("HTTP " + code + " ao consultar BeTor");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
                if (out.size() > maxBytes) throw new IOException("Resposta do BeTor maior que o limite permitido");
            }
            in.close();
            if (code < 200 || code >= 300) throw new IOException("BeTor respondeu HTTP " + code);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    private static String fetchSitePage(String path) throws IOException {
        String safePath = path == null ? "/" : path.trim();
        if (!safePath.startsWith("/") || safePath.contains("..") || safePath.indexOf('\n') >= 0) {
            throw new IOException("Caminho de catálogo inválido");
        }
        PageEntry cached = PAGE_CACHE.get(safePath);
        long now = System.currentTimeMillis();
        if (cached != null && now - cached.storedAt < PAGE_TTL_MS) return cached.body;

        String body;
        try {
            body = fetchText(SITE + safePath, 1300, 2200, MAX_HTML_BYTES, "text/html,application/xhtml+xml");
            PAGE_CACHE.put(safePath, new PageEntry(body));
            if (PAGE_CACHE.size() > 120) {
                for (Map.Entry<String, PageEntry> entry : PAGE_CACHE.entrySet()) {
                    if (now - entry.getValue().storedAt > PAGE_TTL_MS * 2) PAGE_CACHE.remove(entry.getKey());
                }
            }
            return body;
        } catch (IOException first) {
            // A short stale copy is better than making the catalog disappear during a brief CDN issue.
            if (cached != null && now - cached.storedAt < PAGE_TTL_MS * 4) return cached.body;
            throw first;
        }
    }

    private static JSONObject fetchApi(String path, int readTimeout) throws IOException {
        String body = fetchText(API + path, 1300, readTimeout, MAX_JSON_BYTES, "application/json");
        try {
            return new JSONObject(body);
        } catch (Exception e) {
            throw new IOException("Resposta JSON inválida do BeTor", e);
        }
    }

    static JSONArray catalog(String type, String search, int skip) throws IOException {
        String stremioType = "series".equals(type) ? "series" : "movie";
        String path;
        if (search != null && !search.trim().isEmpty()) {
            path = "/search/?q=" + encode(search.trim());
        } else {
            int page = Math.max(1, (Math.max(0, skip) / 40) + 1);
            String section = "series".equals(stremioType) ? "series" : "filmes";
            path = page == 1 ? "/catalogo/" + section + "/"
                             : "/catalogo/" + section + "/" + page + "/index.html";
        }
        String html = fetchSitePage(path);
        JSONArray metas = new JSONArray();
        Set<String> seen = new HashSet<>();

        Matcher links = CATALOG_LINK.matcher(html);
        while (links.find()) {
            String block = links.group();
            String tag = firstTag(block, "a");
            String href = attr(tag, "href");
            String id = imdbFromPath(href);
            if (id.isEmpty() || !seen.add(id)) continue;
            String title = stripTags(firstMatch(block,
                "(?is)<div\\b(?=[^>]*\\bclass\\s*=\\s*['\\\"][^'\\\"]*\\btitle\\b[^'\\\"]*['\\\"])[^>]*>(.*?)</div>"));
            String poster = imageFromBlock(block);
            addMeta(metas, stremioType, id, title, poster);
        }

        // The search worker returns detailed result cards instead of compact poster links.
        Matcher full = FULL_ITEM.matcher(html);
        List<Integer> starts = new ArrayList<>();
        while (full.find()) starts.add(full.start());
        for (int i = 0; i < starts.size(); i++) {
            int start = starts.get(i);
            int end = i + 1 < starts.size() ? starts.get(i + 1) : html.length();
            String block = html.substring(start, end);
            String id = firstMatch(block, "data-item-imdb-id\\s*=\\s*['\"](tt[0-9]+)['\"]");
            if (id.isEmpty()) id = imdbFromPath(firstMatch(block, "href\\s*=\\s*['\"]([^'\"]*/imdb/tt[0-9]+/[^'\"]*)['\"]"));
            if (id.isEmpty() || !seen.add(id)) continue;
            String title = innerText(block, "h1");
            if (title.isEmpty()) title = innerText(block, "h2");
            String poster = imageFromBlock(block);
            addMeta(metas, stremioType, id, title, poster);
        }
        return metas;
    }

    private static void addMeta(JSONArray metas, String type, String id, String title, String poster) {
        title = cleanTitle(title);
        if (title.isEmpty()) title = titleFromCache(id);
        if (title.isEmpty()) title = id;
        TITLE_CACHE.put(id, title);
        JSONObject meta = new JSONObject();
        try {
            meta.put("id", id);
            meta.put("type", type);
            meta.put("name", title);
            if (poster != null && !poster.isEmpty()) meta.put("poster", absolutePoster(poster));
            meta.put("posterShape", "poster");
            META_CACHE.put(id, meta);
            metas.put(meta);
        } catch (Exception ignored) { }
    }

    static JSONObject meta(String type, String rawId) throws IOException {
        IdParts parts = parseId(rawId);
        if (parts.imdb.isEmpty()) throw new IOException("ID IMDb inválido");
        JSONObject cached = META_CACHE.get(parts.imdb);
        if (cached != null) {
            try {
                JSONObject copy = new JSONObject(cached.toString());
                copy.put("id", rawId == null ? parts.imdb : rawId);
                copy.put("type", "series".equals(type) ? "series" : "movie");
                return copy;
            } catch (Exception ignored) { }
        }
        String path = "/imdb/" + parts.imdb + "/";
        String html = fetchSitePage(path);
        String title = innerText(html, "h1");
        if (title.isEmpty()) title = titleFromCache(parts.imdb);
        if (title.isEmpty()) title = parts.imdb;
        title = cleanTitle(title);
        TITLE_CACHE.put(parts.imdb, title);

        String poster = imageFromBlock(html);
        String description = firstMatch(html,
            "(?is)<div\\b[^>]*class\\s*=\\s*['\"][^'\"]*\\bcontent\\b[^'\"]*['\"][^>]*>.*?<p\\b[^>]*>(.*?)</p>");
        description = stripTags(description);

        JSONObject out = new JSONObject();
        try {
            out.put("id", rawId == null ? parts.imdb : rawId);
            out.put("type", "series".equals(type) ? "series" : "movie");
            out.put("name", title);
            if (poster != null && !poster.isEmpty()) out.put("poster", absolutePoster(poster));
            out.put("posterShape", "poster");
            if (!description.isEmpty()) out.put("description", description);
        } catch (Exception ignored) { }
        return out;
    }

    static List<Torrent> torrents(String type, String rawId, int season, int episode) throws IOException {
        IdParts parts = parseId(rawId);
        if (parts.imdb.isEmpty() && parts.tmdb.isEmpty()) return Collections.emptyList();
        if (season <= 0) season = parts.season;
        if (episode <= 0) episode = parts.episode;
        List<Torrent> found = new ArrayList<>();

        // The BeTor detail page already embeds the public magnets; use it first for IMDb IDs.
        if (!parts.imdb.isEmpty()) {
            try {
                String detailPath = "/imdb/" + parts.imdb + (season > 0 ? "/season/" + season : "") + "/";
                found.addAll(torrentsFromHtml(fetchSitePage(detailPath), season, episode));
            } catch (IOException ignored) { }
        }

        // Fallback to the indexed API for TMDB IDs or pages with no embedded torrent rows.
        if (found.isEmpty()) {
            try {
                StringBuilder path = new StringBuilder("/v1/items/?");
                if (!parts.imdb.isEmpty()) path.append("imdb_id=").append(encode(parts.imdb));
                else path.append("tmdb_id=").append(encode(parts.tmdb));
                path.append("&item_type=").append("series".equals(type) ? "tv" : "movie")
                    .append("&page=1&size=100");
                if (season > 0) path.append("&season=").append(season);
                if (episode > 0) path.append("&episode=").append(episode);
                JSONObject page = fetchApi(path.toString(), 1800);
                JSONArray items = page.optJSONArray("items");
                if (items == null) items = page.optJSONArray("results");
                if (items != null) for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null || item.optBoolean("torrent_is_dead", false)) continue;
                    Torrent torrent = torrentFromApi(item, season, episode);
                    if (torrent != null) found.add(torrent);
                }
            } catch (IOException ignored) { }
        }

        Collections.sort(found, new Comparator<Torrent>() {
            @Override public int compare(Torrent a, Torrent b) {
                int seedCompare = Long.compare(b.seeds, a.seeds);
                if (seedCompare != 0) return seedCompare;
                return Long.compare(b.peers, a.peers);
            }
        });
        if (found.isEmpty()) startSearchAsync(type, parts, season, episode);
        return found;
    }

    private static Torrent torrentFromApi(JSONObject item, int season, int episode) {
        String magnet = item.optString("magnet_uri", "");
        String xt = item.optString("magnet_xt", "");
        if ((magnet == null || magnet.isEmpty()) && !xt.isEmpty()) {
            magnet = xt.startsWith("magnet:") ? xt : "magnet:?xt=" + encode(xt);
        }
        String hash = extractHash(magnet);
        if (hash.isEmpty()) hash = extractHash(xt);
        if (hash.isEmpty()) return null;

        Torrent t = new Torrent();
        t.hash = hash;
        t.magnet = magnet == null ? "" : magnet;
        t.name = firstNonEmpty(item.optString("torrent_name", ""), item.optString("magnet_dn", ""), hash);
        t.provider = firstNonEmpty(item.optString("provider_slug", ""), "BeTor");
        t.seeds = item.has("torrent_num_seeds") && !item.isNull("torrent_num_seeds") ? item.optLong("torrent_num_seeds", -1) : -1;
        t.peers = item.has("torrent_num_peers") && !item.isNull("torrent_num_peers") ? item.optLong("torrent_num_peers", -1) : -1;
        t.size = item.has("torrent_size") && !item.isNull("torrent_size") ? item.optLong("torrent_size", -1) : -1;
        JSONArray langs = item.optJSONArray("languages");
        if (langs != null) {
            List<String> languageList = new ArrayList<>();
            for (int i = 0; i < langs.length(); i++) {
                String v = langs.optString(i, "").trim();
                if (!v.isEmpty()) languageList.add(v);
            }
            t.languages = join(languageList, ", ");
        }
        JSONArray files = item.optJSONArray("torrent_files");
        if (files != null) {
            for (int i = 0; i < files.length(); i++) {
                String v = files.optString(i, "");
                if (!v.isEmpty()) t.files.add(v);
            }
        }
        t.fileIndex = chooseEpisodeFile(t.files, season, episode);
        t.trackers.addAll(parseTrackers(t.magnet));
        return t;
    }

    private static List<Torrent> torrentsFromHtml(String html, int season, int episode) {
        List<Torrent> out = new ArrayList<>();
        Matcher matcher = TORRENT_TAG.matcher(html);
        while (matcher.find()) {
            String tag = matcher.group();
            String magnet = attr(tag, "data-torrent-magnet-uri");
            String hash = extractHash(magnet);
            if (hash.isEmpty()) continue;
            Torrent t = new Torrent();
            t.hash = hash;
            t.magnet = magnet;
            t.name = firstNonEmpty(attr(tag, "data-torrent-name"), hash);
            t.provider = firstNonEmpty(attr(tag, "data-provider-url"), "BeTor");
            t.seeds = parseLong(attr(tag, "data-torrent-num-seeds"), -1);
            t.peers = parseLong(attr(tag, "data-torrent-num-peers"), -1);
            t.size = parseLong(attr(tag, "data-torrent-size"), -1);
            t.languages = attr(tag, "data-torrent-languages");
            String files = attr(tag, "data-torrent-files");
            if (!files.isEmpty()) {
                for (String file : files.split(";")) if (!file.trim().isEmpty()) t.files.add(file.trim());
            }
            t.fileIndex = chooseEpisodeFile(t.files, season, episode);
            t.trackers.addAll(parseTrackers(magnet));
            out.add(t);
        }
        return out;
    }

    private static void startSearchAsync(String type, IdParts parts, int season, int episode) {
        String identity = !parts.imdb.isEmpty() ? "imdb:" + parts.imdb : "tmdb:" + parts.tmdb;
        String key = ("series".equals(type) ? "tv:" : "movie:") + identity
            + (season > 0 ? ":" + season : "") + (episode > 0 ? ":" + episode : "");
        long now = System.currentTimeMillis();
        Long previous = SEARCH_STARTED.get(key);
        if (previous != null && now - previous < SEARCH_COOLDOWN_MS) return;
        if (!SEARCH_IN_FLIGHT.add(key)) return;
        SEARCH_STARTED.put(key, now);
        String title = !parts.imdb.isEmpty() ? titleFromCache(parts.imdb) : "";
        if (title.isEmpty()) title = !parts.imdb.isEmpty() ? parts.imdb : parts.tmdb;
        final String itemTitle = title;
        final String itemType = "series".equals(type) ? "tv" : "movie";
        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    StringBuilder url = new StringBuilder("/v1/search/?q=").append(encode(itemTitle));
                    if (!parts.imdb.isEmpty()) url.append("&imdb_id=").append(encode(parts.imdb));
                    else url.append("&tmdb_id=").append(encode(parts.tmdb));
                    url.append("&item_type=").append(itemType).append("&deep=2&scrape_timeout=30&process_raw_item_timeout=30");
                    if (season > 0) url.append("&season=").append(season);
                    if (episode > 0) url.append("&episode=").append(episode);
                    fetchApi(url.toString(), 35000);
                } catch (Exception ignored) {
                } finally {
                    SEARCH_IN_FLIGHT.remove(key);
                }
            }
        }, "NexShare-BeTor-Search");
        thread.setDaemon(true);
        thread.start();
    }

    private static final class IdParts {
        String imdb = "";
        String tmdb = "";
        int season;
        int episode;
    }

    private static IdParts parseId(String raw) {
        IdParts out = new IdParts();
        if (raw == null) return out;
        String id = raw.trim().replace('/', ':');
        String[] parts = id.split(":");
        if (parts.length == 0) return out;
        if (parts[0].matches("(?i)^tt[0-9]+$")) {
            out.imdb = parts[0].toLowerCase(Locale.ROOT);
        } else if (parts[0].equalsIgnoreCase("tmdb")
                && parts.length > 1 && parts[1].matches("^[0-9]+$")) {
            out.tmdb = parts[1];
            if (parts.length > 2) out.season = (int) parseLong(parts[2], 0);
            if (parts.length > 3) out.episode = (int) parseLong(parts[3], 0);
            return out;
        } else {
            return out;
        }
        if (parts.length > 1) out.season = (int) parseLong(parts[1], 0);
        if (parts.length > 2) out.episode = (int) parseLong(parts[2], 0);
        return out;
    }

    private static int chooseEpisodeFile(List<String> files, int season, int episode) {
        if (files == null || files.isEmpty() || season <= 0 || episode <= 0) return -1;
        String s = String.format(Locale.ROOT, "0*%d", season);
        String e = String.format(Locale.ROOT, "0*%d", episode);
        Pattern[] patterns = new Pattern[] {
            Pattern.compile("(?i)s" + s + "[ ._-]*e" + e + "(?:\\D|$)"),
            Pattern.compile("(?i)(?:^|\\D)" + season + "x" + e + "(?:\\D|$)"),
            Pattern.compile("(?i)season\\s*" + season + ".*episode\\s*" + episode)
        };
        for (int i = 0; i < files.size(); i++) {
            String value = files.get(i);
            for (Pattern pattern : patterns) if (pattern.matcher(value).find()) return i;
        }
        return files.size() == 1 ? 0 : -1;
    }

    private static String extractHash(String value) {
        if (value == null || value.isEmpty()) return "";
        String raw = decode(htmlDecode(value));
        int p = raw.toLowerCase(Locale.ROOT).indexOf("urn:btih:");
        if (p >= 0) raw = raw.substring(p + 9);
        else {
            p = raw.toLowerCase(Locale.ROOT).indexOf("btih:");
            if (p >= 0) raw = raw.substring(p + 5);
        }
        int amp = raw.indexOf('&');
        if (amp >= 0) raw = raw.substring(0, amp);
        int semi = raw.indexOf(';');
        if (semi >= 0) raw = raw.substring(0, semi);
        raw = raw.trim();
        if (raw.matches("(?i)^[0-9a-f]{40}$")) return raw.toLowerCase(Locale.ROOT);
        if (raw.matches("(?i)^[a-z2-7]{32}$")) return base32ToHex(raw);
        return "";
    }

    private static String base32ToHex(String value) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        StringBuilder bits = new StringBuilder();
        String upper = value.toUpperCase(Locale.ROOT);
        for (int i = 0; i < upper.length(); i++) {
            int n = alphabet.indexOf(upper.charAt(i));
            if (n < 0) return "";
            String b = Integer.toBinaryString(n);
            while (b.length() < 5) b = "0" + b;
            bits.append(b);
        }
        if (bits.length() < 160) return "";
        StringBuilder hex = new StringBuilder(40);
        for (int i = 0; i < 160; i += 4) {
            int n = Integer.parseInt(bits.substring(i, i + 4), 2);
            hex.append("0123456789abcdef".charAt(n));
        }
        return hex.toString();
    }

    private static List<String> parseTrackers(String magnet) {
        List<String> out = new ArrayList<>();
        if (magnet == null) return out;
        int q = magnet.indexOf('?');
        if (q < 0) return out;
        String query = magnet.substring(q + 1);
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0 || !pair.substring(0, eq).equalsIgnoreCase("tr")) continue;
            String tracker = decode(pair.substring(eq + 1)).trim();
            if (!tracker.isEmpty() && !out.contains(tracker)) out.add(tracker);
        }
        return out;
    }

    private static String imdbFromPath(String href) {
        if (href == null) return "";
        Matcher m = Pattern.compile("/imdb/(tt[0-9]+)(?:/|$)", Pattern.CASE_INSENSITIVE).matcher(href);
        return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : "";
    }

    private static String imageFromBlock(String html) {
        if (html == null) return "";
        Matcher m = Pattern.compile("<img\\b[^>]*>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(html);
        while (m.find()) {
            String tag = m.group();
            String clazz = attr(tag, "class").toLowerCase(Locale.ROOT);
            if (clazz.contains("poster")) {
                String src = attr(tag, "src");
                if (!src.isEmpty()) return src;
            }
        }
        return "";
    }

    private static String absolutePoster(String poster) {
        if (poster == null || poster.isEmpty()) return "";
        if (poster.startsWith("https://") || poster.startsWith("http://")) return poster;
        if (poster.startsWith("//")) return "https:" + poster;
        return SITE + (poster.startsWith("/") ? "" : "/") + poster;
    }

    private static String innerText(String html, String tagName) {
        if (html == null || tagName == null) return "";
        Matcher m = Pattern.compile("(?is)<" + Pattern.quote(tagName) + "\\b[^>]*>(.*?)</"
            + Pattern.quote(tagName) + "\\s*>").matcher(html);
        return m.find() ? stripTags(m.group(1)) : "";
    }

    private static String firstTag(String html, String tagName) {
        if (html == null) return "";
        Matcher m = Pattern.compile("(?is)<" + Pattern.quote(tagName) + "\\b[^>]*>").matcher(html);
        return m.find() ? m.group() : "";
    }

    private static String attr(String tag, String name) {
        if (tag == null || name == null) return "";
        Matcher m = ATTRIBUTE.matcher(tag);
        while (m.find()) {
            if (m.group(1).equalsIgnoreCase(name)) return htmlDecode(m.group(2) != null ? m.group(2) : m.group(3));
        }
        return "";
    }

    private static String firstMatch(String html, String regex) {
        if (html == null) return "";
        Matcher m = Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(html);
        return m.find() ? m.group(m.groupCount()) : "";
    }

    private static String stripTags(String value) {
        if (value == null) return "";
        return TAG.matcher(htmlDecode(value)).replaceAll(" ").replaceAll("\\s+", " ").trim();
    }

    private static String cleanTitle(String value) {
        String title = stripTags(value);
        if (title.isEmpty()) return "";
        title = title.replaceAll("(?i)\\.(mkv|mp4|avi|mov|webm|m4v|mpg|mpeg|ts)$", "");
        title = title.replace('_', ' ').replace('.', ' ').replaceAll("\\s+", " ").trim();
        title = title.replaceAll("(?i)\\b(2160p|1080p|720p|480p|web[- ]?dl|webrip|bluray|blu[- ]?ray|hdtv|hdr10\\+?|dolby[ ._-]?vision|dv|x265|x264|hevc|av1|aac|ddp|dual|dublado|legendado)\\b.*$", "").trim();
        return title.replaceAll("\\s+", " ").replaceAll("[ ._-]+$", "").trim();
    }

    private static String titleFromCache(String id) {
        String title = TITLE_CACHE.get(id);
        return title == null ? "" : title;
    }

    private static String firstNonEmpty(String a, String fallback) {
        if (a != null && !a.trim().isEmpty()) return a.trim();
        return fallback == null ? "" : fallback;
    }

    private static String firstNonEmpty(String a, String b, String fallback) {
        if (a != null && !a.trim().isEmpty()) return a.trim();
        if (b != null && !b.trim().isEmpty()) return b.trim();
        return fallback == null ? "" : fallback;
    }

    private static String join(List<String> values, String delimiter) {
        StringBuilder b = new StringBuilder();
        if (values != null) for (String value : values) {
            if (value == null || value.trim().isEmpty()) continue;
            if (b.length() > 0) b.append(delimiter);
            b.append(value.trim());
        }
        return b.toString();
    }

    private static long parseLong(String value, long fallback) {
        try { return Long.parseLong(value == null ? "" : value.trim()); }
        catch (Exception ignored) { return fallback; }
    }

    private static String htmlDecode(String value) {
        if (value == null) return "";
        String out = value.replace("&amp;", "&").replace("&quot;", "\"")
            .replace("&#39;", "'").replace("&apos;", "'")
            .replace("&lt;", "<").replace("&gt;", ">");
        Matcher m = Pattern.compile("&#(x[0-9a-fA-F]+|[0-9]+);").matcher(out);
        StringBuffer b = new StringBuffer();
        while (m.find()) {
            try {
                String token = m.group(1);
                int code = token.startsWith("x") || token.startsWith("X")
                    ? Integer.parseInt(token.substring(1), 16) : Integer.parseInt(token);
                m.appendReplacement(b, Matcher.quoteReplacement(new String(Character.toChars(code))));
            } catch (Exception e) {
                m.appendReplacement(b, Matcher.quoteReplacement(m.group()));
            }
        }
        m.appendTail(b);
        return b.toString();
    }
}
