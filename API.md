# Ukulele Remote API Reference

Ukulele provides a REST API and STOMP-over-WebSocket interface for remote control (e.g., `ukulele-remote`, Foundry VTT hooks, or custom scripts).

## Authentication

All `/api/**` endpoints require the configured `config.apiToken` (default `"secret"`).

- **Header**: `Authorization`
- **Format**: `<token>` or `Bearer <token>`

When `config.requireWebsocketAuth` is `true` (default), WebSocket STOMP `CONNECT` frames must also include the `Authorization` header using the same token. Invalid or unauthorized requests/subscriptions are rate-limited and tracked by `SecurityService`, and repeated failures temporarily ban the client IP (`429 Too Many Requests`).

## CORS Policy

Allowed origins for both HTTP CORS and `/ws` are controlled by `config.corsOrigins` (comma-separated origin patterns; default `"*"`). Set explicit origins to lock down browser access.

## Volume Scale

Player volume uses a virtual `0–1000` scale (accepted up to `1500` on `POST /api/player/{guildId}/volume` and preset `volume` fields), mapped linearly into `config.minVolume..config.maxVolume` before sending to Lavaplayer.

---

## REST API

Base path: `/api`

### Configuration

#### `GET /api/config`
Returns public remote-client configuration (`useWebsockets`, `pollIntervalFast`, `pollIntervalSlow`).

### Guilds

#### `GET /api/guilds`
Returns connected guilds:
```json
[
  { "id": "123456789", "name": "My Discord Server", "isPlaying": true }
]
```

### Player Status & Queue

#### `GET /api/player/{guildId}`
Returns the current `PlayerStatusDto`:
```json
{
  "guildId": "123456789",
  "isPaused": false,
  "volume": 500,
  "repeatTrack": false,
  "queueLooping": true,
  "currentTrack": {
    "title": "Song Title",
    "author": "Artist Name",
    "uri": "https://youtube.com/...",
    "duration": 180000,
    "position": 45000,
    "isReplayGain": true,
    "replayGainDb": -2.5,
    "cacheState": "MEMORY"
  },
  "remainingDuration": 135000,
  "minVolume": 0,
  "maxVolume": 80,
  "isReplayGainEnabled": true,
  "queueSize": 3,
  "channelId": "987654321",
  "trackFade": true,
  "isFadedOut": false,
  "cacheStats": {
    "enabled": true,
    "pinnedBytes": 123456,
    "lruBytes": 0,
    "totalBytes": 123456,
    "maxBytes": 536870912,
    "pinnedCount": 1,
    "lruCount": 0,
    "queuedLocalCount": 1,
    "queuedInMemoryCount": 1,
    "prefetchingCount": 0
  },
  "historySize": 2,
  "canGoPrevious": true,
  "isDucked": false,
  "lastError": null,
  "activePresetId": 1,
  "activeSfx": null
}
```
- `lastError` is populated for `30s` (`LAST_ERROR_TTL_MS`) after an error event as a polling fallback, and cleared on `stop()`.
- `cacheState` is `"MEMORY"`, `"PREFETCHING"`, `"DISK"` for local tracks, or `null` for remote sources.

#### `GET /api/player/{guildId}/queue`
Returns `TrackDto[]` for the upcoming queue.

#### `GET /api/player/{guildId}/channels`
Returns `VoiceChannelDto[]` (`id`, `name`, `memberCount`, `containsOwner`).

### Playback & Queue Controls

#### `POST /api/player/{guildId}/play`
Resolves tracks asynchronously and returns **`202 Accepted`**. Supports `|`-separated URLs, YouTube search terms, local paths, `local:<hash>` tokens, folders, and `.m3u`/`.m3u8` playlists (every playlist entry is validated against `allowedLocalPaths`). Load/path errors are emitted as `PlayerEventDto` over `/topic/player/{guildId}/events` and mirrored in `lastError`.

**Body:**
```json
{
  "url": "https://www.youtube.com/watch?v=...",
  "channelId": "owner",
  "fadeIn": false,
  "allowEmptyChannel": true,
  "playNext": false
}
```
Returns `409 Conflict` if disconnected, `allowEmptyChannel` is `false`, and the target channel has no human listeners.

#### `POST /api/player/{guildId}/sfx`
Resolves a single one-shot SFX stinger asynchronously and returns **`202 Accepted`**. Plays on a dedicated second Opus stream mixed on demand with primary playback (works even when primary is idle or paused; 0% extra CPU when only one stream is active). Supports URLs, local paths, `local:<hash>` tokens, and `[v:XX]` label volume fallback when `volume` is omitted. Also available in Discord via `/sfx <url_or_path>`.

**Body:**
```json
{
  "url": "local:a1b2c3d4e5f6",
  "volume": 80,
  "channelId": "owner",
  "allowEmptyChannel": true
}
```
- `volume` (optional): `1–150`% (falls back to `[v:XX]` label volume, then current guild volume).
- Returns `400 Bad Request` if `url` is blank, and `409 Conflict` if disconnected, `allowEmptyChannel` is `false`, and the target channel has no human listeners.

#### `POST /api/player/{guildId}/sfx/stop`
Stops any currently playing SFX stinger (`200 OK`) without interrupting primary playback.

#### `POST /api/player/{guildId}/pause`
Pauses playback.

#### `POST /api/player/{guildId}/resume`
Resumes playback (reconnects to voice if needed). Optional body: `{ "channelId": "...", "allowEmptyChannel": true }`.

#### `POST /api/player/{guildId}/skip`
Skips the current track (or `0..index`). Optional body:
```json
{ "index": null, "fade": true }
```
When `fade` is `true`, triggers a fade-out skip even when `trackFade` is `false` (falling back to immediate stop if paused, faded out, or no filter is attached).

#### `POST /api/player/{guildId}/previous`
Restarts the current track (to its start offset or `0`) if past 3 seconds and `!force`, otherwise steps back through the bounded in-memory history (cap 30) and pushes the interrupted track back to the queue head. Optional body: `{ "force": false }`.

#### `POST /api/player/{guildId}/stop`
Disconnects from voice, stops playback, clears the queue, and resets `isDucked`, `lastError`, and `activePresetId`.

#### `POST /api/player/{guildId}/shuffle`
Shuffles the upcoming queue.

#### `POST /api/player/{guildId}/volume`
Sets the player volume (`0–1500`). Body: `{ "volume": 500 }`.

#### `POST /api/player/{guildId}/repeat`
Sets single-track repeat. Body: `{ "repeat": true }`.

#### `POST /api/player/{guildId}/loop`
Sets queue looping. Body: `{ "loop": true }`.

#### `POST /api/player/{guildId}/seek`
Seeks to `position` (ms). Body: `{ "position": 60000 }`.

#### `POST /api/player/{guildId}/move`
Moves the bot to a voice channel (`"owner"` or channel ID). Body: `{ "channelId": "987654321" }`.

#### `POST /api/player/{guildId}/remove`
Removes the queued track at 0-based `index`. Body: `{ "index": 0 }`.

#### `POST /api/player/{guildId}/reorder`
Moves a queued track from `fromIndex` to `toIndex`. Body: `{ "fromIndex": 2, "toIndex": 0 }`.

#### `POST /api/player/{guildId}/say`
Sends a text message (1–2000 chars) to the guild's last-used Discord text channel. Body: `{ "text": "Hello!" }`.

### Fade & Narration Duck Controls

#### `POST /api/player/{guildId}/fade`
Enables or disables automatic track fade transitions. Body: `{ "fade": true }`.

#### `POST /api/player/{guildId}/fade-out`
Smoothly fades the current track out to silence (`isFadedOut = true`) without changing master `volume`.

#### `POST /api/player/{guildId}/fade-in`
Smoothly fades the current track back in (`isFadedOut = false`).

#### `POST /api/player/{guildId}/duck`
Sets or toggles narration ducking (`0.25x` orthogonal PCM gain multiplier, ~350ms ramp, persists across track starts and mid-track filter rebuilds; cleared on `stop()`). Optional body: `{ "duck": true }` (omitting `duck` or passing `null` toggles).

### Search & Local Library

#### `GET /api/library/search?q=&offset=0&limit=50`
Searches indexed files, folders, and `.m3u`/`.m3u8` playlists under `config.allowedLocalPaths` (bypasses Discord's 25-choice cap and owner restriction; returns safe `local:<hash>` tokens instead of full server paths).
```json
{
  "items": [
    { "token": "local:a1b2c3d4e5f6", "name": "Tavern.mp3", "relativePath": "Ambience/Tavern.mp3", "isDirectory": false }
  ],
  "total": 1,
  "offset": 0,
  "limit": 50,
  "hasMore": false,
  "indexedCount": 142
}
```

#### `GET /api/library/browse?parent=`
Returns immediate children (directories first, then files, naturally sorted) of the given folder token (`parent` defaults to `""` for root) along with `breadcrumbs` from `Library` (`""`) down to `parent`. Uses the in-memory indexed cache with no disk traversal.
```json
{
  "parentToken": "local:d1e2f3a4b5c6",
  "parentName": "Ambience",
  "breadcrumbs": [
    { "token": "", "name": "Library" },
    { "token": "local:d1e2f3a4b5c6", "name": "Ambience" }
  ],
  "items": [
    { "token": "local:a1b2c3d4e5f6", "name": "Tavern.mp3", "relativePath": "Ambience/Tavern.mp3", "isDirectory": false }
  ],
  "indexedCount": 142
}
```

#### `GET /api/search?q=&limit=5`
Searches YouTube via `ytsearch:` (`limit` clamped `1..10`). Returns:
```json
[
  { "title": "Tavern Ambience", "author": "Channel", "uri": "https://www.youtube.com/watch?v=...", "duration": 3600000 }
]
```

### Scene Presets (DB-Backed)

Presets are persisted via Flyway (`V6__scene_presets.sql`) and scoped per guild (unique by `(guild_id, name)`). Also activatable from Discord via `/scene <name>`.

#### `GET /api/player/{guildId}/presets`
Returns `ScenePresetDto[]`:
```json
[
  {
    "id": 1,
    "guildId": "123456789",
    "name": "Tavern",
    "tracks": "local:a1b2c3d4e5f6|https://www.youtube.com/watch?v=...",
    "volume": 450,
    "repeatTrack": false,
    "queueLooping": true,
    "trackFade": true,
    "isDucked": false,
    "updatedAt": 1735000000000
  }
]
```

#### `POST /api/player/{guildId}/presets`
Creates or upserts a preset by `(guildId, name)`. Body (`ScenePresetRequest`): `name`, `tracks` (`|`-separated), optional `volume` (`0–1500`), `repeatTrack`, `queueLooping`, `trackFade`, `isDucked`.

#### `PUT /api/player/{guildId}/presets/{presetId}`
Updates an existing preset by ID (scoped to `guildId`).

#### `DELETE /api/player/{guildId}/presets/{presetId}`
Deletes a preset by ID (`204 No Content`).

#### `POST /api/player/{guildId}/presets/{presetId}/activate`
#### `POST /api/player/{guildId}/presets/by-name/{name}/activate`
Connects to voice if needed, resolves `tracks` (supports `local:<hash>` and `.m3u`/`.m3u8`), replaces the queue atomically, applies saved flags/volume, sets `activePresetId`, and cross-fades out the current track when `fade` is `true`. Optional body:
```json
{ "channelId": "owner", "fade": true, "allowEmptyChannel": true }
```

### Cache, Diagnostics, & Security

#### `GET /api/cache`
Returns global `LocalFileMemoryCache` stats (`CacheStatsDto`).

#### `POST /api/cache/clear`
Evicts unpinned LRU cache entries and returns the updated `CacheStatsDto`.

#### `GET /api/diagnostics`
Returns `DiagnosticsDto`: `version`, `uptimeMs`, `javaVersion`, `jda`, `jvm`, `cache`, `lastCanary`, and sanitized `cipher` (`configured`, `endpoint` as scheme+host+port only, `ok`, `latencyMs`, `error`, `checkedAtEpochMs` — never exposes `youtubeRemoteCipherPassword`). Never blocks on network probes.

#### `POST /api/diagnostics/canary?source=`
Runs an on-demand playback canary (HTTP(S) URL only; defaults to the built-in YouTube canary) and refreshes the asynchronous remote cipher health check. Scheduled runs also DM `config.ownerId` on failure (throttled to once per 6 hours, reset on recovery).

#### `GET /api/security/stats`
Returns `{ "unauthorizedAttempts": <count> }`.

#### `POST /api/security/reset`
Resets the unauthorized-attempt counter.

---

## WebSockets (STOMP)

- **Endpoint**: `/ws`
- **Allowed subscribe topics** (enforced by `WebSocketConfig`):
  - `/topic/player/{guildId}` — `PlayerStatusDto` updates whenever playback state changes.
  - `/topic/player/{guildId}/events` — `PlayerEventDto` async notifications:
    ```json
    {
      "id": "uuid",
      "type": "ERROR",
      "code": "LOAD_FAILED",
      "source": "https://example.com/bad",
      "message": "Failed to load ...",
      "timestampMs": 1735000000000
    }
    ```
  Subscribing to any other destination fails and counts as a failed auth attempt against the client IP.
