# NexShare ↔ Nuvio stream lifecycle

## Confirmed client behavior

In Nuvio Native Legacy 2.0.8 (normal non-Vidaa build), `src/rede.c`
uses `nv_url_sonda()` to validate a candidate URL with an asynchronous
`GET` and `Range: bytes=0-63`, with a 64-byte response cap. This is a
source-resolution probe, not the media player's playback request.

Before this fix, addon stream links pointed directly to
`/addon/<key>/stream?h=<infoHash>`. Nuvio's resolver sent its 64-byte probe to
that same route, which could create a torrent, wait for metadata, select the
media file and start HLS/FFmpeg before Nuvio had chosen the source.

## Changes in this branch

- Addon stream results now point to `/addon/<key>/play`. That route redirects
  to `/stream` with a random, short-lived, one-use probe token.
- The Nuvio resolver follows the redirect and issues its `GET Range: bytes=0-63`.
  The stream route consumes the token and answers this single preflight with a
  small response, without calling DownloadManager, libtorrent, FFmpeg or HLS.
- The token is consumed even when the first request is a normal media GET.
  That means actual player requests later in the same URL — including a real
  `Range: bytes=0-63` request — are not mistaken for source probes.
- Direct/legacy stream URLs without a valid one-use token are never given fake
  media bytes; their Range requests follow the ordinary playback route.
- New addon-playback torrents are marked metadata-only and ephemeral before
  libtorrent registers them. Their data is isolated in an app-private,
  per-session directory, not mixed with persistent user downloads.
- Actual playback requests refresh a two-minute lease. Expired temporary
  addon tasks stop dependent HLS sessions first, then release their torrent
  task and isolated files. Existing user downloads and the persistent
  `/addon/files` picker flow are excluded.
- HLS shutdown waits for FFmpeg and its feeder thread before deleting the
  session directory. If the process does not exit, its files are preserved
  rather than racing a deletion.
- The addon torrent's selected video is isolated to a 64 MiB piece-priority
  window ahead of the contiguous frontier. Pieces outside that window are
  ignored until playback advances; this rule applies only to temporary addon
  playback, not ordinary Download Station torrents.
- FFmpeg has a second 64 MiB output-ahead limit measured as completed/in-flight
  HLS segment bytes generated minus HLS media bytes delivered to the TV. When
  the TV falls behind, FFmpeg pauses its input feeder until segments are consumed.
- The first HLS playlist request waits at most 8 seconds for a segment before
  returning a reloadable EVENT playlist. The metadata wait in the addon route
  remains capped at 7 seconds; this keeps the two sequential server-side waits
  below Nuvio's manual first-frame deadline in the normal path.
- The previous `EXT-X-ALLOW-CACHE` output tag was removed because LG documents
  it as unsupported by the webOS native player:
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
A TV playback check is still required later; no test is requested from the user
while they are experiencing anxiety or physical symptoms.
