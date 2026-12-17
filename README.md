# Anime Phoenix - Cloudstream repository

Cloudstream plugin for **anime-phoenix.com** (Arabic subtitles, direct .mkv playback).

## Add it in Cloudstream

Settings -> Extensions (Repositories) -> Add repository, and paste:

```
https://raw.githubusercontent.com/sasa4x2r/anime-phoenix/main/repo.json
```

## What the plugin does

- Home rows come from the site's open sitemaps (latest anime, latest episodes, movies), so they work even when the HTML pages are behind a Cloudflare challenge.
- Search uses the site's `/api/search.php` endpoint with the HMAC signature it requires.
- Series pages are read from the page's JSON-LD (title, poster, synopsis, genres) plus the episode pills.
- Playback decrypts the encrypted player vault each episode page ships (`#px-vlt` + `data-s` + `--px-vt`) and returns the direct `.mkv` mirrors, with a fallback for the older `<source>` layout.

## Building

The prebuilt plugin is committed as `AnimePhoenixProvider.cs3`. To rebuild locally:

```
./gradlew AnimePhoenixProvider:compileDebugKotlin
```

then dex the classes with `d8` and zip `classes.dex` + `manifest.json` into the `.cs3`. The GitHub Actions workflow is included for reference; note that upstream's `com.lagradost:cloudstream3:pre-release` stub currently fails to resolve from jitpack, which is why the artifact is built and committed rather than produced by CI.

## Notes

- The site's first mirror host (`new.anime-phoenix.workers.dev`) no longer resolves; the plugin lists all mirrors, so pick another server if one fails.
- Nothing here stores credentials or tokens.

## Providers in this repository

- **Anime Phoenix** (`AnimePhoenixProvider.cs3`) - anime-phoenix.com
- **MySeed** (`MySeedProvider.cs3`) - myseed.sbs (Arabic movies and series)
