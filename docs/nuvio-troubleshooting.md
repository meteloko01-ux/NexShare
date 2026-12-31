# Nuvio / Stremio playback troubleshooting matrix

This document maps the Nuvio Legacy 2.0.8 → NexShare → BitTorrent → FFmpeg → HLS → LG webOS playback path. It separates confirmed behavior from hypotheses: a displayed metric is evidence about one stage, not proof that the next stage works.

## Read the pipeline from left to right

| Stage | Evidence to inspect | What a failure means |
|---|---|---|
| Addon / scraper | Configured scraper URL, Testar addon, returned stream list | NexShare may not have received a usable source. The scraper is not silently replaced by another provider. |
| Source identity | InfoHash, magnet parsing, selected file index | Wrong/stale hash, malformed magnet or invalid file index can select a different torrent or no file. |
| Metadata | `metadata` status, trackers attached/requested, peers and seeds | Before metadata arrives, the app does not know file names, file sizes or piece layout. A 34 GB label is not yet relevant to payload download if metadata is still missing. |
| Peer discovery | Connected peers, seeds, tracker/DHT/LSD state | Tracker URLs being attached/requested do not prove that an announce succeeded or that a usable peer was found. DHT/UDP may be blocked or discovery may simply be slow. |
| Piece scheduling | First piece, actual priority, first six pieces, window bounds | A torrent can receive later pieces while the first piece remains missing. Total bytes are not the same as bytes readable from offset zero. |
| Disk / file mapping | File index/path, source exists, file bytes, available storage, task error | Low storage, file-selection errors, Android file/path problems or disk I/O errors can stop progress even with peers. |
| Contiguous reader | Contiguous bytes from the selected file start | FFmpeg is deliberately fed only verified bytes with no holes. If contiguous is zero, FFmpeg should wait rather than read sparse/incomplete data. |
| FFmpeg | Process alive, input bytes, output bytes, exit code, stderr tail | Input 0 usually means no contiguous source was supplied; input increasing/output 0 points to probing, codec/container, or FFmpeg output issues. A stopped process/error points to execution or media failure. |
| HLS server | Session ID, playlist/segment counts, HTTP status, generated segments | 401 = rejected authorization; 410 = session ended/expired; 502 = FFmpeg unavailable; 503 = resource/first segment not ready. Check the actual resource and timestamp. |
| TV client | LG User-Agent, playlist requests, segment requests, bytes delivered | Playlist but no segment requests means the client did not progress to media retrieval. Segments requested but no bytes delivered points to HLS resource/auth/session handling. |
| Cleanup / Android lifecycle | Auto-cleanup setting, last request, process/service state, Android battery/background behavior | An idle lease may expire during a long pause. Doze, process termination or network/Wi-Fi changes may interrupt the stream. |

## Common symptom patterns

### 1. Metadata timeout with zero peers and zero seeds
Example: `metadados não chegaram em 7000 ms (peers=0, seeds=0, trackers_attached=4, trackers_requested=4)`.

- Confirmed: the torrent metadata had not arrived by the deadline; the application had not yet learned the file list or actual sizes.
- Not proven: that the torrent is dead, that the file is too large, or that FFmpeg/TV caused the failure.
- Possible causes: no swarm currently responding, tracker announce/DNS/UDP failure, blocked DHT/UDP, slow discovery, or transient network conditions.
- Note: the Nuvio Legacy 2.0.8 playback request is kept within a 5–7 second metadata wait to avoid exceeding the client request window. Raising it without changing the client contract can cause the player to abandon the request.

### 2. Peers and seeds exist, but the first piece never completes
- Connected-peer count and seed count are swarm-level counts. They do not say which peer is unchoked or currently uploading a requested block.
- `pieceAvailability()` counts connected peers advertising a piece; libtorrent does not include seeders in that metric. An advertised count is not a guarantee of transfer.
- The torrent's total downloaded bytes and selected-file bytes can include pieces later in the file. Only contiguous verified bytes from the first byte are directly readable by the streaming feeder.
- In v1.10.57, the addon window uses a priority gradient: frontier = 7, next two = 6, next three = 5, rest = normal. This gives the first missing piece a distinct rank, but cannot force an unresponsive/choked peer to upload it.
- If data keeps arriving but contiguous remains zero, inspect the first-piece sample, its availability and whether the gradient is visible. A later stage of investigation may require per-peer request/unchoke or block-queue telemetry; do not infer this from availability alone.

### 3. File bytes are positive but contiguous bytes remain zero
Possible explanations include later pieces arriving out of order, the first piece not being verified, an incorrect file index/path mapping, or file/piece boundary handling. Compare:
- selected file index, path and size;
- native `havePiece` for the file's first piece;
- first-piece availability and priority;
- first six sample entries;
- `fileBytes` versus `contiguousBytes`.

If the first piece is complete but contiguous remains zero, investigate file offset/index mapping and disk visibility rather than changing peer timeouts.

### 4. Priority is not what the window claims
The monitor should show the *native* priority from the torrent handle, not just the desired window. If the first piece is not TOP_PRIORITY or the remaining sample has no gradient, inspect whether file-priority updates reset piece priorities after the window was applied. Avoid repeated `prioritizeFiles()` calls: in this application they can recreate part-file state and have previously been associated with native races.

### 5. Storage and filesystem errors
The downloader pauses active torrents below approximately 2 GiB free and resumes them above approximately 3 GiB. Check the task error and free space before blaming the swarm. Also inspect whether the file exists, whether the selected path belongs to the exact torrent/file reference, and whether Android returned a disk/file error. The app-private ephemeral folder is removed by the addon cleanup path only after dependent HLS/FFmpeg work has stopped.

### 6. FFmpeg and media compatibility
- FFmpeg input = 0 and contiguous = 0: upstream torrent bytes are not yet readable; codec diagnosis is premature.
- FFmpeg input grows but output remains 0: inspect FFmpeg stderr, process state, probe/analyze delay, container and codec support.
- FFmpeg exits with a non-negative exit code: use the captured stderr tail and exit code; do not assume HDR/DV itself is the cause.
- FFmpeg produces segments: continue to the HLS and TV stages; segment generation alone does not prove the LG requested or decoded them.

### 7. HLS and LG delivery
- Playlist request count > 0 proves the TV reached the playlist endpoint, not that it fetched media segments.
- Segment request count > 0 proves it asked for segments; use HTTP response status and delivered bytes to identify success/failure.
- HTTP 401, 410, 502 and 503 must be interpreted with the associated request timestamp so an old response is not blamed on a newer attempt.
- A User-Agent mentioning webOS/GStreamer identifies the client request path but does not prove that the TV decoder accepted the content.
- Verify that the URL points to the Redmi's LAN IP (not 127.0.0.1/localhost), both devices can communicate on the network, and no AP/client isolation or firewall blocks the stream.

### 8. Automatic cleanup and background operation
Nuvio Legacy 2.0.8 does not provide a reliable playback-ended callback. The addon uses request inactivity as a lease, so a long pause can look like playback ended. Turn off automatic cleanup or increase the idle window when testing pauses. Do not manually clear addon temporary torrents while playback is active. Android battery restrictions, process death, Wi-Fi changes and loss of network can also break long sessions; confirm service/process state before attributing a failure to HLS.

## Minimum evidence bundle for a failed attempt

Use **Copiar relatório completo** from the addon monitor. The most useful fields are:
1. attempt timestamp, InfoHash, request status and last error;
2. trackers requested/attached, peers, seeds and torrent speed;
3. selected file index/path/size, total torrent bytes, selected-file bytes and contiguous bytes;
4. first piece plus first six pieces: have/priority/availability;
5. FFmpeg process, input/output, exit code and stderr tail;
6. HLS session, playlist/segment counts, request path, HTTP status, User-Agent and delivered bytes.

## Confirmed limits versus hypotheses

- Confirmed by implementation: the addon metadata wait is capped at 7 seconds; the addon torrent uses isolated temporary storage and a 64 MiB piece window; FFmpeg input is gated by contiguous verified bytes; HLS has a separate segment-delivery stage.
- Confirmed by the recent logs: one source had no peers/seeds when its metadata deadline expired; a different source had peers/seeds and transfer speed while its first piece and contiguous bytes were still zero.
- Plausible but not yet proven: tracker/DHT reachability issues for the metadata timeout, unchoked/slow peer behavior for the missing first piece, Android disk contention, and LG client/decoder limitations.
- Not established without device testing: that all sources can start, that the new priority gradient fixes every swarm, or that the physical LG can play every container/codec combination.


## v1.10.58: determine why the first piece is stalled

The current diagnostics include the native partial download queue. For the selected file's first six pieces, inspect:
- `queued`: whether the piece has a partial download/active request entry;
- `blocksRequested`: blocks currently requested from peers;
- `blocksFinished`: blocks received and complete;
- `blocksWriting`: blocks waiting for/on disk write;
- recent `piece_finished` / `hash_failed` events and per-piece hash-failure counts.

Interpretation:
- First piece not queued, while later pieces are queued/complete and availability is nonzero: the picker/priority/selection state is not scheduling the frontier as expected.
- First piece queued, requested > 0, finished/writing = 0 over repeated snapshots: requests are pending but blocks are not arriving; inspect peer choke/unchoke, request timeout and peer disconnect telemetry.
- Finished/writing increases but `havePiece` remains false: the piece is still incomplete or its disk write/hash check has not completed.
- Repeated `hash_failed` for the first piece: peers sent bytes, but the piece failed integrity verification and is being retried.


## v1.10.59: piece-window sentinel correction

The addon maintenance loop previously used the selected file's last torrent piece as a sentinel for a late native piece-priority reset. The last piece can overlap the next file in a multi-file torrent, so its effective priority is not a safe signal that the selected file's isolation was reset. A false positive could reapply IGNORE across the entire selected file and rebuild the 64 MiB window repeatedly while a piece was in flight.

The sentinel now uses the first piece just beyond the active window, but only when that piece is strictly inside the selected file (before its final piece). The diagnostic report exposes `pieceIsolationResetCount`, `pieceIsolationSentinelPiece`, `pieceIsolationSentinelPriority` and `pieceIsolationLastResetAt`. A repeated-reset count means the native priorities changed unexpectedly after setup; zero means this reset loop was not observed during the capture.


## v1.10.60: HLS playlist URI compatibility

When FFmpeg has generated segments and the playlist endpoint returns HTTP 200, but the TV has not requested any segment, the failure is after playlist delivery and before segment delivery. The server now rewrites each segment URI to an absolute URL using the incoming Host and the forwarded protocol (falling back to the direct HTTP/HTTPS connection scheme). This avoids requiring an embedded client to resolve a root-relative URI.

The monitor now includes the sanitized served playlist preview (the `token` value is redacted), playlist byte length, segment URI count, first segment URL, and client request path/Host/protocol/Range. If `hlsPlaylistSegmentCount` is positive while `hlsSegmentRequests` remains zero, compare the first absolute URL and preview with the TV request host. If segment requests appear but return 401/400/404/410/503, follow the server response path instead.


## v1.10.61: extension-bearing HLS URLs for webOS

LG's webOS media-option guidance says that the native player automatically selects HLS when the media URL contains the `.m3u8` suffix (with a supported HLS MIME type). Previously NexShare exposed the playlist at `/api/hls?session=...&file=index.m3u8`; the URL path itself ended at `/api/hls`, so the `.m3u8` existed only in a query parameter. That may prevent the TV's native transport selection even though an HTTP request returns playlist content.

The addon now redirects to `/api/hls/index.m3u8?...` and emits segment URIs as absolute URLs ending in `.ts`. WebApi normalizes `/api/hls/index.m3u8` and `/api/hls/segNNNNNN.ts` into the existing authenticated handler; the old query-based route remains accepted for compatibility. The report includes the actual served playlist, with token values redacted.


## v1.10.62: prevent long-GOP HLS startup timeout

The LG log showed an HTTP 503 at approximately the 15-second startup boundary while the addon was converting a long-GOP HEVC MKV. FFmpeg's HLS muxer normally cuts a segment on the next keyframe after `hls_time`; a long GOP can therefore postpone the first complete segment beyond the embedded player's startup deadline.

The HLS muxer now uses `temp_file+split_by_time` with the existing 2-second segment target. This keeps video in stream-copy mode but allows segment boundaries between keyframes, so the first segment can be published without waiting for a distant keyframe. This can affect seeking and some players' handling of non-keyframe segment boundaries, so physical LG playback remains the final validation.

The addon report also counts historical HTTP 503 responses separately for playlist and segment requests, and exposes `lastHlsResponseReason` (`playlist_first_segment_timeout`, `segment_file_missing_after_wait`, or `segment_zero_length`). This prevents a later HTTP 200/206 from hiding an earlier startup 503.


## v1.10.63: keep the LG player alive while piece zero is downloading

The 1.10.62 report showed a valid active partial-piece transfer (100 blocks complete, 24 requested, peers advertising piece zero) while FFmpeg correctly waited for verified contiguous bytes. Returning HTTP 503 after a 15-second playlist wait turned this ordinary torrent startup delay into Nuvio's fatal `300 Network Error`.

The HLS handler now waits only 2.5 seconds for a real first segment. If it is still unavailable but FFmpeg remains alive, NexShare replies HTTP 200 with a temporary `EVENT` Media Playlist (no `ENDLIST`) instead of 503. The LG/GStreamer client can reload the same playlist until FFmpeg appends actual completed segments. Once the first segment is present, the normal playlist body is served unchanged. HTTP 502 remains reserved for an FFmpeg process that has actually exited.

The monitor separately counts temporary waiting playlists and 503 responses for playlist/segment requests. This change does not bypass torrent piece verification or feed incomplete bytes to FFmpeg.


## v1.10.64: wait for a real first segment before replying to LG

The 1.10.63 capture showed that LG/GStreamer fetched two temporary EVENT playlists with zero segments, then did not request the playlist again after FFmpeg had generated 25 real segments. It therefore never learned the segment URLs, and `hlsSegmentRequests` remained zero even though the torrent's first piece was verified and FFmpeg had produced output.

The server no longer returns an empty startup playlist. It keeps the initial playlist request open for up to 13.5 seconds and responds only after FFmpeg has atomically published a real first segment. This stays below the approximately 15-second player network timeout observed in the capture. If no segment exists by then, a specific 503 is returned with the measured startup wait; the monitor exposes `lastHlsStartupWaitMs` and counts playlist/segment 503s separately.

The FFmpeg HLS target was reduced from 2 seconds to 1 second (still with `split_by_time` and video stream-copy) to make the first complete segment available sooner. No unverified torrent blocks are passed to FFmpeg.


## v1.10.65: advertise HLS on the URL Nuvio actually hands to the player

The 1.10.64 report showed a single GET to `/api/hls/index.m3u8` with User-Agent `Nuvio/1.0 (webOS)`, followed by zero GStreamer segment requests, even though FFmpeg had produced 74 segments. This is consistent with Nuvio Legacy 2.0.8 validating a redirected URL but retaining the original source URL for the native player.

Nuvio 2.0.8's webOS media-load path distinguishes HLS by the `.m3u8` URL suffix. Its CDN redirect cache intentionally does not store same-host/local redirects, so the NexShare LAN redirect chain cannot be relied upon to replace the original URL before playback. In 1.10.65 the addon manifest now advertises `/play/index.m3u8`; the original source URL and `/play` route retain that suffix; the intermediate `/stream` probe hop intentionally stays extensionless so Nuvio's validation request consumes only the one-use probe, while the real player request then reaches `/api/hls/index.m3u8`. Both old extensionless routes remain supported for saved links. The one-use `probe` behavior is preserved.

This targets the URL handed to uMS, not just the final HTTP playlist. Validation still requires a physical LG test: the expected next report is a GStreamer request to the playlist followed by one or more `.ts` segment requests and nonzero HLS bytes delivered.


### 1.10.65 route detail

The source URL returned in `addonStreams` ends in `/play/index.m3u8`. Nuvio's `video_tocar` therefore sees the HLS suffix on the ORIGINAL URL. `/play/index.m3u8` redirects to the existing extensionless `/stream` route, where the one-use `probe` token still protects Nuvio's source-validation GET. The real playback GET consumes the already-used token, starts the torrent/HLS session and redirects to `/api/hls/index.m3u8`. Keeping only the original URL HLS-shaped avoids having Nuvio's `playlistVazia` validation treat the intermediate probe endpoint as the final playlist.


## v1.10.66: remove the extensionless handoff hop and identify the actual player request

The 1.10.65 capture confirmed that FFmpeg was producing HLS output (22.7 MB and 13 generated segments) and that Nuvio's own User-Agent fetched a valid 200 playlist, but no segment request followed. The report therefore did not prove that webOS/GStreamer ever opened the source URL.

The addon manifest still returns `/play/index.m3u8`, but this route now enters the normal stream handler directly. The old intermediate `/stream` redirect is removed from the new playback path; the response goes from the original HLS-shaped URL to `/api/hls/index.m3u8` in one redirect. The legacy `/stream` route remains for saved links.

Nuvio source validation and the native player may request the same source separately. The HLS session is now reused by InfoHash + selected file index while its FFmpeg process is alive, preventing a second validation/player request from spawning a duplicate FFmpeg process for the same torrent file.

The activity report now counts requests to the original `/play/index.m3u8` path by User-Agent (`addonPlayNuvioRequests` and `addonPlayGstreamerRequests`) and records the last method, User-Agent and Range. This separates Nuvio source validation from the request made by the LG native pipeline.

This is a targeted handoff correction, not confirmed playback. The physical LG test must still show a GStreamer request followed by one or more `.ts` segment requests and nonzero HLS bytes delivered.


## v1.10.67: serve HLS from the original player URL

The v1.10.66 report exposed two limitations in the previous handoff and its
telemetry: the original `/play/index.m3u8` request still returned HTTP 302
to `/api/hls/index.m3u8`, and `addonPlayGstreamerRequests` was a cumulative
counter while the last User-Agent field represented only the latest request.
A nonzero lifetime counter therefore did not prove GStreamer participated
in the current playback attempt.

The current flow keeps a one-use `probe` token on the original
`/play/index.m3u8` source URL. Nuvio's first `GET Range: bytes=0-63`
consumes it and receives a small synthetic 206 response without starting
libtorrent or FFmpeg. A later request to the same URL serves the actual
HLS manifest directly with HTTP 200 and
`application/vnd.apple.mpegurl`; the player no longer depends on following
a 302 to the internal playlist endpoint. Absolute `.ts` segment URLs still
use the authenticated HLS segment handler.

For the next report, inspect `lastHlsRequestPath` and
`lastHlsUserAgent` together:
- `/addon/<key>/play/index.m3u8` plus Nuvio UA = source validation read.
- The same path plus GStreamer UA = native player manifest read.
- `hlsSegmentRequests > 0` and `hlsHttpBytesSent > 0` = the player reached
  segment delivery; this still does not by itself prove decoded video frames.
- A 503 with `playlist_first_segment_timeout` means verified contiguous
  torrent bytes or FFmpeg output did not make a first segment within the
  13.5-second startup window. Check `contiguousBytes`,
  `ffmpegInputBytes`, `ffmpegOutputBytes`, `ffmpegError` and the partial
  block queue before changing the torrent source.
