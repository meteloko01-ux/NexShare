# NexShare ↔ Nuvio stream lifecycle

## Confirmed client behavior

In Nuvio Native Legacy 2.0.8 (normal non-Vidaa build), `src/rede.c`
uses `nv_url_sonda()` to validate a candidate URL with an asynchronous
`GET` and `Range: bytes=0-63`, with a 64-byte response cap. This is a
source-resolution probe, not the media player's playback request.

Before this fix, NexShare handled that request through the regular
`/addon/<key>/stream?h=<infoHash>` path. That path could create a torrent,
wait for metadata, select the media file and start HLS/FFmpeg while Nuvio
was still only deciding whether the URL was a usable candidate.

## Changes in this branch

- `HEAD` and the exact Nuvio `GET Range: bytes=0-63` probe receive a small,
  immediate response. The probe does not call DownloadManager, libtorrent,
  FFmpeg or HLS.
- The subsequent real player request still goes through the normal stream
  path and starts the selected torrent/media pipeline.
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

## Diagnostic interpretation

- Nuvio `curl 7` means the TCP connection could not be established; it is
  separate from codec/FFmpeg errors. The phone server may have been
  unavailable or unreachable for that request.
- WebOS `errorCode: 0 / No Error` acknowledges a webOS API call; it is not
  proof that the media pipeline produced frames.
- Nuvio's “As fontes desta lista são P2P (torrent)” message is a source-filter
  explanation shown when P2P sources exist but none passes the selected
  filters. It is not a NexShare network error.
- Torrent downloaded bytes are aggregate progress; FFmpeg can only consume
  verified bytes contiguous from offset zero. A high total download count
  does not guarantee a large contiguous prefix.

## Validation scope

The GitHub Actions workflow compiles the Android Java sources, assembles the
isolated test APK, checks its package identity and verifies its signature.
That validates compilation and packaging, not playback on a physical LG TV.
A TV playback check is still required later; no test is requested from the user
while they are experiencing anxiety or physical symptoms.
