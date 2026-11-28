> **Laras** is a modified fork maintained by PiwApiw, based on Mochy Music by realidkroo. The original GPL-3.0 licence and source attribution are retained; see [NOTICE](NOTICE) and [LICENSE](LICENSE).
>
> The source code is hosted in the [public Laras repository](https://github.com/Rafly0078/Laras-Music). No downloadable APK release has been published yet. Upstream release and community links are not Laras links.
>
> Upstream source: [Mochy Music by realidkroo](https://github.com/realidkroo/mochy-music).

<div align="center">
  <img src="assets/laras-logo.svg" alt="Laras music player logo" width="360" />
  <br />
  <strong>Music for Android</strong><br />
  <sub>Maintained by PiwApiw · Android 8+ · GPL-3.0</sub>
</div>


> [!WARNING]
> This app still on beta!, expect some bugs! reporting it will be useful too!!!

---

## Hhhh-how to install? :3

No APK release is available yet. Once published, download it from the [GitHub Releases page](https://github.com/Rafly0078/Laras-Music/releases), not from an untrusted mirror.

For local development, build from this source tree with the commands below. Android 8+ is supported; Android 7 is unofficial.

---

## Interface

The inherited screens, interactions, animations, and playback features remain unchanged; this fork updates the app identity and launcher artwork.

---
# FAQ
Q - Is it safe to log in? (read this before signing in)

A - Tbh, you never have to log in to use this thing btw. Search, play, lyrics and downloads work without an account. Signing in is only for syncing your YouTube Music library, importing playlists from Spotify / Apple Music / Tidal, and Discord status

**How the sign-in works**
- Laras opens the service's own sign-in page; it never sees your password.
- Laras stores only the session token the service returns, on this phone.
- Tokens are used only to contact the service you signed in to.
- Laras is a GPL-3.0 fork; its upstream attribution remains in About and the bundled notices.


Q - Pls add liquid glass

A - No, and not now. maybe in form of modules created by someone in the future


Q - Monochrome/flac stream doesnt work

A - The service is unavailable right now; this checkout has no Laras community endpoint.


Q - Animation is too slow, can you speed it up?

A - You can speed it up on customize page.


Q - Official Desktop app?

A - Later


Q - App too laggy, how to fix?

A - Disabling blur will helps


Q - Can i contribute?

A - Ofc


Q - Can you add less spacing for the player

A - You can customize it yourself

Q - I hate this app, i dont want to use it
A - Nobody is forcing you to use this

---

## How to build it yourself

You only need this if you want to change the code. If you just want to use the app, use the install steps above.

### What you need
- A Mac, Linux or Windows computer with screen
- [Android Studio](https://developer.android.com/studio) (latest stable). It brings JDK 21 and the Android SDK with it
- Android SDK 36 and NDK `27.0.12077973`. Android Studio offers to download both the first time you open the project
- About 10 gb free disk space, the first build downloads a lottt
- A phone with USB debugging on, or an emulator.

### Steps

Open this checkout's root folder in Android Studio and let Gradle finish syncing. Android Studio creates `local.properties` with your SDK path.

1. Build and install on your connected phone:
   ```bash
   ./build.sh --debug -i
   ```
2. Or build an APK for manual installation:
   ```bash
   ./build.sh --debug
   adb install -r apk-generated/*-debug.apk
   ```

Handy options (see `./build.sh --help` for all of them):

| Command | What it does |
|---|---|
| `./build.sh --debug -i` | debug build, installs and opens it on your phone |
| `./build.sh --release -cc` | release build for arm64 and universal |
| `./build.sh -fd --release` | F-Droid flavor, without the self-update permission |
| `./build.sh -k` | stops stuck Gradle builds |

Use **debug** while you are playing around; it builds faster. Debug installs alongside the release app as `com.laras.music.debug`, so it does not replace it.
### Optional keys
Laras builds without these optional API keys. Only the corresponding integration is disabled if a key is omitted. Put keys in `local.properties` (never commit it):
```properties
LASTFM_API_KEY=...
LASTFM_SECRET=...
DISCORD_CLIENT_ID=...
```

Never commit your keys. Libre.fm works without any key.

### Fork configuration

Set Laras-owned public links in `branding.properties`. `github.repository` takes `owner/repository`; leave an endpoint empty until that service is available. Empty values do not redirect to the upstream developer's release, community, donation, or module services.

Normal local builds do not need GitHub CLI. Publishing with `./build.sh --release -commit "release notes"` requires `github.repository`, the Git `origin`, and the GitHub CLI repository context to point to the same fork. The script refuses to publish if they do not match.

Before submitting changes, compile Kotlin:

```bash
./gradlew :app:compileArm64FossDebugKotlin
```

On Windows, use `gradlew.bat :app:compileArm64FossDebugKotlin`.

### If the build fails
- `Unresolved reference` or Hilt errors that make no sense: delete the `build/` folders and `.gradle/` and build again.
- Stuck or weird Gradle: `./build.sh -k`, then try again.
- Wrong Java: make sure Gradle uses JDK 21 (Android Studio → Settings → Build Tools → Gradle → Gradle JDK).
The public Laras issue tracker is [here](https://github.com/Rafly0078/Laras-Music/issues). Include the complete build error when requesting help.

Want to send a fix? Read [CONTRIBUTING](.github/CONTRIBUTING.md) first.


---
## Disclaimer

Laras is an independent, unofficial GPL-3.0 fork maintained by PiwApiw. It is provided as is, without warranty of any kind.

- Laras is free software and has no paywall or advertising plan.
- Laras does not host, store, or distribute music. Content is fetched from third-party services when requested and may stop working.
- It is **not affiliated with, endorsed by, or sponsored by** YouTube, YouTube Music, Google, Spotify, Apple, Last.fm, Shazam, Discord, or any other connected service.
- You are responsible for how you use the app, including service terms and local copyright law.
- Laras began as a modified fork of Mochy Music by realidkroo; keep the original license and attribution notices.

---

<!-- mochy-credit:start · f208ad37 -->
## Forking Mochy

Forks are welcome, that's what open source is for! Just two asks:

- **Keep the credit.** If you rename it, please keep credits of this app, the other project that helped mochy possible.
- **Keep it free.** Mochy is not monetized and never will be. Please don't put features behind a paywall. A donation page is fine.

<!-- mochy-credit:end -->

---

## These incredible project helped mochy a lot! check them out too :3

- **Mochy Music** by [realidkroo](https://github.com/realidkroo) ([Repository](https://github.com/realidkroo/mochy-music)) — Laras is a modified fork of this app; its original attribution and GPL-3.0 notices remain intact.
- **ViviMusic** by [vivizzz007Z](https://github.com/vivizzz007Z) )[Their repo](https://github.com/vivizzz007/vivi-music)) -- For the base app. This app is a fork from this project.
- **Metrolist** by [Mostafa Alagamy](https://github.com/mostafaalagamy) ([Repository](https://github.com/mostafaalagamy/Metrolist)) -- For the base framework.
- **SimpMusic** by [maxrave-dev](https://github.com/maxrave-dev) ([Repository](https://github.com/maxrave-dev/SimpMusic)) -- For the lyrics API provider.
- **Archivetune** by [Rukamori](https://github.com/rukamori) ([Repository](https://github.com/rukamori/ArchiveTune)) -- For design and architectural inspiration.
- **RiMusic / InnerTube** by [fast4x](https://github.com/fast4x) ([Repository](https://github.com/fast4x/RiMusic)) -- For YouTube Music InnerTube API service wrapper.
- **LRCLib** by [tranxuanthang](https://github.com/tranxuanthang) ([Repository](https://github.com/tranxuanthang/lrclib) / [Website](https://lrclib.net/)) -- For synchronized LRC lyrics provider integration.
- **Monochrome Music** by [monochrome-music](https://github.com/monochrome-music) ([Repository](https://github.com/monochrome-music/monochrome) / ([Website](https://monochrome.st)) -- Flac streams, visit their web, very cool one.
- **Auto Eq** ([Web](https://autoeq.app)) -- The equalizer database
- **lrc.red** ([Web](https://lrc.red)) -- Word-timed lyrics for millions of songs, free for everyone
- **InnertubeX** by [nyxiereal](https://github.com/nyxiereal) [Their repo](https://github.com/metrolistGroup/innertubex) For The Youtube stream extration lib

---

## Open source APIs mochy talks to!!

These are the open source apis and server we get gets its lyrics, streams and data from. They r free for everyone because of these good people, so go give them a star!

- **LyricsPlus** by [Ibra Al Tabian](https://github.com/ibratabian17) ([repos](https://github.com/ibratabian17/LyricsPlus)) s
- **Better Lyrics API** by [Boidushya](https://github.com/boidushya) ([repos](https://github.com/better-lyrics/api)) 
- **LRCLIB** by [tranxuanthang](https://github.com/tranxuanthang) ([repos](https://github.com/tranxuanthang/lrclib) / [Website](https://lrclib.net/)) 
- **SimpMusic Lyrics** by [maxrave-dev](https://github.com/maxrave-dev) ([repos](https://github.com/maxrave-dev/SimpMusic))
- **Unison Lyrics** ([repos](https://github.com/better-lyrics/unison))

---
## Laras activity

Release history and project statistics will appear after this fork's repository is configured.

