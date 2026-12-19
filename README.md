
<p align="center">
  <img src="assets/PixelPlayerOSS.svg" alt="App Icon" height="200"/>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-11%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android 11+">
  <img src="https://assets.liversprojects.uk/LSPSAPVD.svg" alt="Approved At LiversProjects.uk" height="28">
</p>

<p align="center">
  <img src="assets/screenshot_home.png" alt="PixelPlayer LV home screen" width="180"/>
  <img src="assets/screenshot_now_playing_video.png" alt="PixelPlayer LV now playing synced music video screen" width="180"/>
  <img src="assets/screenshot_now_playing_song.png" alt="PixelPlayer LV now playing cover art screen" width="180"/>
</p>

<p align="center">
  <img src="assets/screenshot_library.png" alt="PixelPlayer LV library screen" width="180"/>
  <img src="assets/screenshot_lyrics.png" alt="PixelPlayer LV synced lyrics screen" width="180"/>
  <img src="assets/screenshot_about.png" alt="PixelPlayer LV about screen" width="180"/>
</p>

## What It Is

PixelPlayer LV is an Android music player maintained by [@livrweb](https://github.com/livrweb). It focuses on local playback, self-hosted music libraries, expressive Material 3 UI, and user-controlled online lookups.

The app works offline by default. Optional online services are disabled until you enable them in setup or settings.

Package name: `liver.pixelplayeross`

## Why This Exists

PixelPlayer LV keeps the player FOSS-oriented and removes integrations that are not part of that direction.

Cloud playback is limited to self-hosted sources: Navidrome/Subsonic and Jellyfin.

The LV stands for Liver's Version. This is NOT the original Pixel Player OSS. That will be owned by @PixelPlayerHQ and never by me.

## Features

| Area | Highlights |
| --- | --- |
| Playback | Media3 playback engine, FFmpeg support, gapless playback, crossfade, custom transitions, queue controls, shuffle, repeat, sleep timer, external file playback |
| Music Video & Artwork | Synced full-frame Music Video mode with Song/Video toggle and metadata-fitted rounded framing, animated GIF cover art with Animated/Static toggle, local artwork, album-art palette extraction, optional Deezer artist image lookup |
| Library | Local scanning for MP3, FLAC, AAC, OGG, WAV, M4A, albums, artists, genres, folders, favorites, playlists, stats, metadata editing |
| Self-hosted | Navidrome/Subsonic and Jellyfin login, sync, streaming, artwork, and app-private offline downloads |
| Lyrics | Embedded lyrics, local `.lrc` files, synced lyrics view, lyrics import/editing, optional LRCLIB lookup |
| Metadata | On-demand MusicBrainz matching for recording, release, and artist identifiers |
| UI | Jetpack Compose, Material 3, dynamic color, light/dark themes, Glance widgets, animated player surfaces, Material 3 app icon export |
| Backup | Preferences, playlists, favorites, lyrics, stats, and app state backup/restore |

## Online Services

PixelPlayer LV separates offline playback from network lookups.

| Service | Purpose | Default |
| --- | --- | --- |
| Navidrome/Subsonic | Self-hosted library sync, streaming, and offline downloads | User login required |
| Jellyfin | Self-hosted library sync, streaming, and offline downloads | User login required |
| MusicBrainz | On-demand metadata matching and identifier enrichment | Only when requested |
| LRCLIB | Search online lyrics when local or embedded lyrics are missing | Off |
| Deezer | Fetch missing artist artwork and cache it locally | Off |

LRCLIB and Deezer can be enabled during first-run setup or later from `Settings > Music Management > Optional online services`. MusicBrainz searches run only when you choose the lookup action for a track.

## Requirements

| Requirement | Version |
| --- | --- |
| Android | 11 or newer, API 30+ |
| JDK | 21 |
| Android SDK | compile/target 37 |

<p align="center">
  Original by <a href="https://github.com/lostf1sh">lostf1sh</a>
</p>
<p align="center">
  Logo designed by <a href="https://github.com/NPSummers">Aureal</a>.
</p>
