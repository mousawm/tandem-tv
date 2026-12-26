# Tandem

[![Tests](https://github.com/mousawm/tandem-tv/actions/workflows/tests.yml/badge.svg)](https://github.com/mousawm/tandem-tv/actions/workflows/tests.yml)

An Android TV app that plays films, series and live TV from the add-ons, channel lists and torrents you choose.

Tandem has no films of its own and comes with no add-ons that provide any. Only play what you're allowed to watch where you live. It isn't connected to Stremio, Syncler, Trakt, Simkl or MyAnimeList.

![Home on a TV, with rows of stills from silent films](docs/home.jpg)

| | |
|---|---|
| ![A film's page](docs/film.jpg) | ![Live TV with a guide](docs/live.jpg) |
| ![Two channels side by side](docs/two.jpg) | ![Home, a film and Live TV on a phone](docs/phone.png) |

The pictures show stills from silent films of the 1920s, and made-up channels.

## What it does

- Plays a torrent while it downloads and keeps only a small part of it on the TV
- Works with Stremio add-ons, M3U channel lists and XMLTV guides
- Plays with ExoPlayer or VLC inside the app, or hands over to Kodi and other players
- Finds subtitles and can match them to the voices
- Records live TV to the TV, a USB drive, a shared folder or Nextcloud, and reminds you of programmes
- Shows two channels side by side
- Gets the next episode ready while the current one ends
- Has profiles with a PIN, and children's profiles with ages, time limits and bedtimes
- Keeps in step with Trakt, Simkl and MyAnimeList, and several TVs in step through your own storage
- Works on phones as well, with a layout of its own
- Speaks English, Arabic, German, Spanish, French and Turkish

## Install it

You need Android 7 or newer. Download the newest `Tandem.apk` from [Releases](../../releases/latest) and open it on the TV. After that, Tandem tells you when there's a newer version.

## Build it

You need JDK 17 or newer, the Android SDK with its NDK, Go 1.27 and Gradle 9.5.

1. Build the torrent engine. `GO` is the Go program and `NDK_BIN` is the NDK's `toolchains/llvm/prebuilt/<system>/bin` folder.

   ```sh
   GO=go NDK_BIN=/path/to/bin sh engine/build.sh
   ```

2. Build the app.

   ```sh
   gradle :app:assembleRelease
   ```

To sign it with your own key, put a `keystore.properties` file with `file`, `password` and `alias` next to this one. Android only updates an app with a file signed by the same key, so your own build can't replace the one from Releases.

`gradle :app:testDebugUnitTest` runs the tests of the app. `go test -tags disable_libutp ./...` in `engine` runs those of the engine. GitHub runs both after every change.

## Where things are

| Folder | What's in it |
|---|---|
| `app` | The app, in Kotlin with Jetpack Compose |
| `engine` | The torrent engine, in Go. It runs as its own process and serves the film to the player |
| `app/src/main/assets/lang` | Translations, one `English = translation` per line |
| `tools/ages` | Makes `ages.bin`, the list of age ratings, from Wikidata |

## Licence

Tandem is free software under the [GNU General Public License, version 3](LICENSE). It comes without any warranty.

It's built on [anacrolix/torrent](https://github.com/anacrolix/torrent) (MPL 2.0), [AndroidX Media3](https://github.com/androidx/media) (Apache 2.0), [Jellyfin's FFmpeg decoder](https://github.com/jellyfin/jellyfin-androidx-media) (GPL 3.0), [libVLC](https://code.videolan.org/videolan/vlc-android) (LGPL 2.1), OkHttp and Coil (Apache 2.0), ZXing (Apache 2.0), NanoHTTPD (BSD) and [go-smb2](https://github.com/hirochachacha/go-smb2) (BSD). The lettering is [Alexandria](https://github.com/Gue3bara/Alexandria) (SIL Open Font License 1.1). Age ratings come from Wikidata (CC0).
