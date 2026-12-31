# NexShare ↔ Nuvio stream lifecycle

## Confirmed client behavior

In Nuvio Native Legacy 2.0.8 (normal non-Vidaa build), `src/rede.c`
uses `nv_url_sonda()` to validate a candidate with `GET Range: bytes=0-63`
and a 64-byte response cap. In `src/streams.c`, an HLS-shaped final URL
(`.m3u8`) can then receive a separate small playlist check through
`playlistVazia()`. These resolver requests are not the same as the media
player's later read.

## Current v1.10.67 request flow

1. The addon manifest returns the original URL
   `/addon/<key>/play/index.m3u8?h=<hash>&probe=<one-use-token>`. The path
   retains the `.m3u8` suffix that webOS uses to select HLS.
2. Nuvio's first `GET Range: bytes=0-63` consumes the token and receives a
   small synthetic `206` response. This preflight does not create a torrent,
   wait for metadata, start FFmpeg or create an HLS session.
3. A subsequent request to that exact same URL has no usable probe token.
   It enters the real addon stream path, selects the torrent file, starts or
   reuses the FFmpeg/HLS session, and waits for the first real segment.
4. The original `/play/index.m3u8` request receives the actual HLS playlist
   directly as HTTP 200 with MIME
   `application/vnd.apple.mpegurl`. There is no 302 handoff to
   `/api/hls/index.m3u8`, so the native player does not need to follow an
   addon-to-API redirect.
5. Segment URIs in that playlist are absolute URLs under
   `/api/hls/segNNNNNN.ts`. Segment authentication, range handling,
   per-segment accounting and HLS session checks remain on the existing
   authenticated HLS handler.
6. Later Nuvio and GStreamer requests to the original source URL reuse the
   active HLS process for the same InfoHash + selected file index. The HLS
   request telemetry records the User-Agent and path of the client that
   actually received the manifest, rather than relying on a lifetime counter.

The one-use token is deliberately on the original `.m3u8` URL. The previous
v1.10.65 extensionless `/stream` probe hop and the v1.10.66 302 to
`/api/hls/index.m3u8` are superseded. Legacy `/play` and `/stream` routes
remain available for saved links.

## Changes in this branch

- New addon-playback torrents remain metadata-only and ephemeral before
  libtorrent registers them. Payload is isolated in an app-private,
  per-session directory rather than mixed with persistent downloads.
- The addon torrent's selected video is isolated to a 64 MiB piece-priority
  window ahead of the contiguous frontier. This applies only to temporary
  addon playback, not ordinary Download Station torrents.
- FFmpeg has a configurable output-ahead limit measured as generated HLS
  segment bytes minus media bytes delivered to the TV. When the TV falls
  behind, the FFmpeg feeder pauses until segments are consumed.
- HLS startup waits for a real segment before sending the playlist. The
  original player-facing route uses a 13.5-second upper bound, below the
  approximately 15-second startup timeout observed on the LG player.
- HLS segment URLs remain absolute and authenticated. The previous
  `EXT-X-ALLOW-CACHE` output tag remains omitted because LG documents it as
  unsupported by the webOS native player:
  https://webostv.developer.lge.com/develop/specifications/streaming-protocol-drm

## Diagnostic interpretation

- Nuvio Legacy 2.0.8's `escolha manual nao abriu em 25004 ms` is its
  25-second first-frame watchdog (`FONTE_MANUAL_PRAZO_MS` in
  `src/fontevolta.h`). It means the player did not report a first frame in
  time; it is not an HTTP status and does not, by itself, prove that NexShare
  lost the network connection. HLS bytes can be generated and delivered while
  the TV decoder/player still has not produced its first frame.
- WebOS `errorCode: 0 / No Error` acknowledges a webOS API call; it is not
  proof that the media pipeline produced frames.
- Nuvio's “As fontes desta lista são P2P (torrent)” message is a source-filter
  explanation shown when P2P sources exist but none passes the selected
  filters. It is not a NexShare network error.
- Torrent downloaded bytes are aggregate progress; FFmpeg can only consume
  verified bytes contiguous from offset zero. A high total download count
  does not guarantee a large contiguous prefix. The 64 MiB piece window is
  intended to keep the next requested pieces near the file's readable frontier.

## Validation scope

The GitHub Actions workflow compiles the Android Java sources, assembles the
isolated test APK, checks its package identity and verifies its signature.
That validates compilation and packaging, not playback on a physical LG TV.
A TV playback check on the target webOS model is still required to confirm
that its native player decodes and renders the first frame.


## v1.10.51 — Playback buffer and addon cleanup

- Nuvio addon playback now has a configurable disk-backed HLS lead limit (64–256 MiB, default 128 MiB). This is separate from the BitTorrent piece window and the HLS ahead value is reported by the activity monitor.
- The addon cleanup policy is configurable: automatic cleanup can be enabled/disabled and the inactivity window can be set from 10 seconds to 30 minutes (default 60 seconds). HLS playlist and segment requests refresh the activity lease; after the configured idle window, FFmpeg/HLS is stopped before the isolated addon torrent directory is deleted.
- The manual cleanup action removes only tasks marked fromAddon and ephemeral. It does not remove regular Download Station tasks, user-created Torrent Player sessions, or files in Download/NexShare.
- HLS session folders left behind by a process crash are removed when the next process creates its first HLS session; active HLS sessions are process-local and are not resumed after a restart.
- The Nuvio 2.0.8 addon protocol does not expose a reliable playback-ended/100%-watched callback. Automatic cleanup therefore uses inactivity (no further HLS/player HTTP requests) as its completion signal. A long pause exceeding the configured window is indistinguishable from ending playback and can trigger deletion.


## v1.10.52 — Per-install HTTPS identity

- Removed the shared PKCS#12 private key and its fixed password from the APK assets.
- On first service start, the app generates a unique RSA certificate/key pair and stores the PKCS#12 file under its private internal files directory. The keystore password is randomly generated and stored only in app-private preferences.
- The local HTTPS listener uses that installation-specific identity. `/api/cert` now exports the matching public certificate, including the local hostname, loopback names and the LAN IPv4 address available when the identity is first created.
- Android cloud backup is disabled so the private TLS identity is not copied to another installation through app backup.
- Existing Windows/WebDAV clients that trusted the old bundled certificate should remove that old NexShare trust entry and import the new certificate from `/api/cert`. Cloudflare's public HTTPS endpoint is unaffected.
- The previously bundled key must be considered compromised. Removing its asset from the current tree does not erase old Git history; the new code no longer uses or trusts that key.


## v1.10.53 — HLS startup reliability and request diagnostics

- The embedded HTTP server now emits the standard reason phrase for HTTP 302 (Found), used by the addon HLS redirect, as well as the other common redirect codes.
- The initial HLS playlist request waits up to 15 seconds for a real first segment. If FFmpeg is still active but no segment is ready, the server returns HTTP 503 with Retry-After rather than a zero-segment EVENT playlist.
- The addon activity panel now exposes HLS playlist-request and segment-request counts, the latest resource/method, response status and User-Agent. This makes it possible to tell whether the LG followed the redirect, loaded the playlist, and requested media segments.
- These changes improve startup handling and observability. Playback still needs validation on the physical LG webOS 7.6 device; CI compilation does not establish AVPlay runtime compatibility.


## v1.10.54 — Stable scraper results and truthful piece-window diagnostics

- Saving cleanup/buffer settings no longer clears the scraper result cache. The cache is invalidated only when the configured scraper URL actually changes; the dedicated **Limpar cache** action remains available.
- The scraper cache setting now follows the UI contract: **0 = no cache**. When set to zero, every stream lookup fetches fresh results and neither returns nor stores an older cached list.
- The Nuvio activity monitor now prints the actual selected-file piece-isolation state and the real current piece-window bounds/count/size. It no longer labels every torrent as a fixed 64-piece window.
- The manual **Apagar temporários do addon agora** action still intentionally terminates all addon-owned temporary torrent sessions and removes their partial payload. Reopening a cleared source starts a new torrent session and must reacquire metadata and pieces from the swarm.


## v1.10.55 — Native piece-state diagnostics

- The addon monitor now reads the selected torrent's native libtorrent state for the first piece and the current streaming-window piece: verified presence, actual piece priority, and the number of connected peers advertising that piece.
- The monitor also lists the first six selected-file pieces, making it possible to distinguish a missing first piece, a priority that did not stick, and a piece that connected peers do not advertise.
- The availability metric counts connected peers that advertise a piece; libtorrent does not include seeders in that metric. A zero therefore must be interpreted alongside the displayed seed count.
- This release adds observability only. It does not claim to fix swarm availability or establish successful playback on the physical LG TV.


## v1.10.56 — Playback dashboard and diagnostic drawer

- Replaced the plain-text Nuvio monitor with a summary dashboard and a six-stage view: request, metadata, first torrent piece, FFmpeg, HLS and TV delivery.
- Added a swipe-open technical drawer with the active torrent, swarm, selected file, actual piece priorities and availability sample, FFmpeg input/output and exit state, HLS request status, User-Agent, cleanup configuration and raw activity API snapshot.
- The browser keeps a bounded local event timeline for source/hash changes, request outcomes, metadata errors, first-piece completion, contiguous-byte progress, FFmpeg state changes and HLS segment delivery. Events are local to the web UI and are included in copied reports.
- The complete diagnostic report combines the inferred failure stage, recent event history and a sanitized API snapshot. Magnet URLs are omitted from the report while the InfoHash is retained.
- The metadata timeout setting is now clamped to 5,000–7,000 ms, matching the effective Nuvio Legacy 2.0.8 playback request limit. The dashboard's manual refresh continues to work when automatic polling is paused.


## v1.10.57 — Startup piece scheduling and selection consistency

- The addon-only 64 MiB look-ahead window now uses a priority gradient instead of marking every incomplete piece TOP_PRIORITY. The first missing piece at the contiguous frontier receives priority 7, the next two receive 6, the next three receive 5, and the remaining pieces in the bounded window keep normal priority.
- The gradient is re-applied by the existing 700 ms torrent-maintenance worker and is calculated from the verified contiguous frontier. Completed pieces are left untouched; pieces outside the isolated window remain ignored as before.
- Native piece deadlines and sequential ranges remain disabled. The project removed those calls after reports of native aborts on unusual torrents with the bundled libtorrent4j 2.1.0-39; this release does not reintroduce them.
- Nuvio file selection is now performed inside the single confirmed prioritizeFile() operation. The previous setSelection() followed immediately by prioritizeFile() could invoke native prioritizeFiles() twice during startup, despite the project's known .part-file race.
- Diagnostics expose `priorityStrategy=frontier-gradient-v1` and explicitly distinguish peers advertising a piece from peers actually sending its blocks. An advertised-piece count is not an upload/unchoke guarantee.
- This is a safer scheduling change based on the observed "bytes received, zero contiguous bytes" symptom. It does not guarantee a remote peer will upload the first piece, and physical playback remains to be validated.


## v1.10.58 — First-piece queue and integrity diagnostics

- `pieceDiagnostics` now queries the native libtorrent partial-piece download queue and reports whether each of the first six selected-file pieces is queued, with block counts (finished, writing and requested).
- The addon activity response includes total partial-queue entries and detailed counters for the first piece, allowing a report to distinguish a piece that the picker never scheduled from one with outstanding requests.
- The native alert listener now records bounded per-torrent `PIECE_FINISHED` and `HASH_FAILED` events. The monitor reports lifetime event totals and the most recent 48 piece events, with recent counts for the selected file's first piece.
- Diagnostic classification uses that evidence to distinguish: not in download queue; requests pending without finished/writing blocks; blocks progressing but piece not yet complete; and hash verification failures.
- No timeout or native deadline policy is changed by this diagnostic release.
- The mobile monitor now has a fixed viewport height, a single inner scrollable drawer body with `min-height:0`, a non-scrolling header and no nested scroll box for raw JSON. This prevents the parent catalogue/window from consuming vertical swipes intended for technical details.


## v1.10.67 — Keep validation separate and serve the manifest in place

- Restored a one-use preflight token as a query parameter on the original
  `/play/index.m3u8` URL. This matches Nuvio 2.0.8's `Range: bytes=0-63`
  validation behavior without redirecting to an extensionless URL.
- The synthetic probe is consumed before any torrent/FFmpeg work. Nuvio's
  subsequent `.m3u8` playlist check, and later the native player request,
  enter the real streaming path.
- Replaced the remaining HTTP 302 handoff with a direct HTTP 200 playlist
  response from `/play/index.m3u8`. Absolute segment URLs still use the
  authenticated `/api/hls/segNNNNNN.ts` handler.
- Playlist telemetry now records the actual User-Agent and request path for
  the direct manifest response. This is stronger evidence than the
  cumulative `addonPlayGstreamerRequests` counter.
- CI validation covers compilation/package/signature only. Actual HLS segment
  requests and first-frame playback on the physical LG remain required.


## v1.10.76 — Reuso de HLS e diagnóstico da etapa bloqueada

- Antes de consultar metadados ou reaplicar prioridades no torrent, o addon procura uma sessão HLS ativa que corresponda ao InfoHash e ao índice do arquivo. Uma repetição do pedido reaproveita o processo FFmpeg existente.
- A resolução de fontes é serializada porque altera a seleção do torrent e campos compartilhados. Pedidos de playlist e segmentos HLS continuam em sua rota separada e não ficam bloqueados por essa serialização.
- Uma nova requisição do addon não zera mais o ID da sessão HLS, contadores de pedidos ou a última resposta HLS. O reset global anterior podia apagar a atividade da TV enquanto uma nova tentativa ainda estava resolvendo a fonte.
- A contagem de bytes de arquivos servidos diretamente passa a ser local à requisição. Segmentos HLS continuam contabilizados na sessão HLS correspondente, sem serem zerados por um novo pedido do manifesto.
- A API de atividade mostra etapa atual, idade da etapa, pedido em andamento, número de pedidos ativos do addon, processos HLS ativos e a sessão correspondente ao último InfoHash.
- As mudanças tratam repetição de resolução e telemetria concorrente. Elas não comprovam a decodificação de quadros; o teste físico na LG continua necessário.
