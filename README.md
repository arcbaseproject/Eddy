<p align="center"><img src="logo.png" alt="Eddy logo" width="112"></p>

# Eddy

<p align="center"><a href="https://discord.gg/Q5NXwwwDph"><img src="https://img.shields.io/badge/Discord-Join%20chat-5865F2?logo=discord&logoColor=white" alt="Join the Eddy Discord"></a></p>

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=app.eddy.browser"><img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" height="80" alt="Get it on Google Play"></a>
  <a href="https://github.com/arcbaseproject/Eddy/releases"><img src="https://raw.githubusercontent.com/Kunzisoft/Github-badge/main/get-it-on-github.png" height="80" alt="Get it on GitHub"></a>
</p>

> **Beta.** Eddy is in active development. Expect rough edges.

A fast, lightweight, privacy-focused Android browser built on the system WebView, with a Material 3
Expressive interface. Kotlin, Jetpack Compose, no ads, no analytics, no telemetry.

Eddy is an original app. It takes its *feel* (floating one-hand chrome, expressive shapes, springy
motion, a calm start page) from the lightweight-browser school of design, but shares no code, name,
icons or assets with any other browser.

## Community

Questions, bug reports and feedback are welcome on the [Eddy Discord](https://discord.gg/Q5NXwwwDph).
Bugs can also be reported as [GitHub issues](https://github.com/arcbaseproject/Eddy/issues).

## Screenshots

<p align="center">
  <img src="docs/screenshots/home.png" width="180" alt="Start page with the search bar and the floating bottom bar">
  <img src="docs/screenshots/browsing.png" width="180" alt="Browsing a page with the single bottom bar">
  <img src="docs/screenshots/menu.png" width="180" alt="Page menu with full screen, playback speed and translate">
</p>
<p align="center">
  <img src="docs/screenshots/tabs.png" width="180" alt="Tab switcher with live previews and folders">
  <img src="docs/screenshots/site.png" width="180" alt="Site panel with ad and tracker blocking and permissions">
  <img src="docs/screenshots/privacy.png" width="180" alt="Privacy settings: ad blocking, tracker protection, HTTPS-only and incognito">
</p>

## Install and update

Get Eddy on [Google Play](https://play.google.com/store/apps/details?id=app.eddy.browser), which keeps
it updated for you.

Or download the APK from [GitHub releases](https://github.com/arcbaseproject/Eddy/releases). Play
builds use the same signing key as the GitHub releases, so you can switch between them without
uninstalling. The APK does not update itself. To get updates automatically, use
[Obtainium](https://obtainium.imranr.dev):

1. In Obtainium, tap **Add App**.
2. Paste `https://github.com/arcbaseproject/Eddy` as the source URL.
3. Turn on **Include prereleases**. Every Eddy release is a beta published as a GitHub pre-release,
   so Obtainium finds no updates without this setting.
4. Tap **Add**, then install.

## Build

Requirements: JDK 21+ (tested on 26), Android SDK with platform 37 and build-tools 37.

```
./gradlew :app:assembleDebug        # debug APK
./gradlew :app:assembleRelease      # R8-shrunk release APK (~6 MB, unsigned)
./gradlew :app:testDebugUnitTest    # unit tests
./gradlew :app:lintDebug            # lint
```

`minSdk 29`, `targetSdk 37`. Stack: AGP 9.4, Kotlin 2.4, Compose BOM 2026.09 with Material 3
1.5 (Expressive), Room, DataStore, androidx.webkit, androidx.graphics-shapes.
No image-loading library: favicons and thumbnails are handled by small dedicated caches.

## Packaging

Store listing text and screenshots live in `fastlane/metadata/android/en-US/`, the layout
IzzyOnDroid reads directly from the repository. Each release is a signed APK attached to a
[GitHub release](https://github.com/arcbaseproject/Eddy/releases), with the changelog under
`fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`.

## Architecture

```
app/src/main/java/app/eddy/browser/
  EddyApp, AppContainer      manual DI; everything heavy is lazy
  MainActivity               edge-to-edge host, file chooser, runtime permissions, fullscreen/PiP
  browser/
    BrowserViewModel         single source of UI state (screens, omnibox, prompts, find, chrome)
    TabManager               tab list, live-WebView budget, eviction, persistence, closed-tab stack
    BrowserTab               per-tab snapshot state
    WebViewFactory           builds WebViews, applies global + per-site policy (JS, UA, cookies, blocking)
    EddyWebViewClient/ChromeClient, EddyWebView (scroll + pull-to-refresh callbacks)
    Prompts                  permission coordinator, prompt/effect models
    BrowserScreen, Omnibox, MenuSheet, SiteInfoSheet, ErrorPage, ...   Compose UI
  home/  tabs/  bookmarks/  history/  downloads/  settings/           feature screens
  privacy/                   ContentBlocker, SitePermissions, FilterUpdateService
  data/                      models, DataStore settings, Room database
  ui/                        theme (palettes, tokens), shapes (morphing), components, animation
```

Browsing logic (tabs, WebView policy, blocking, downloads) is independent of Compose; the UI only
observes snapshot state and calls ViewModel functions. Anything needing an Activity (file picker,
runtime permissions, external apps, fullscreen video) leaves the ViewModel as a `UiEffect`.

### Notable behaviours

- **Tabs and memory.** At most four WebViews stay alive. Older tabs are serialised (full back/forward
  history) and rebuilt on demand; `onTrimMemory` drops all but the visible one. Tab state survives
  process death. Previews live in a byte-bounded LRU and on disk.
- **Incognito.** Uses a separate WebView *profile* (androidx.webkit multi-profile) whose cookies and
  storage are deleted when the last incognito tab closes. On WebViews without multi-profile support
  incognito still skips history/cache/thumbnails but shares cookies (Settings > Privacy says so).
- **Second account tabs.** Use one more, permanent WebView profile, so a site can be signed in to two
  accounts at once. History, bookmarks, site settings and saved passwords stay shared. The menu hides them
  on WebViews without multi-profile support.
- **Blocking.** Lists are parsed once and cached on disk, then matched on WebView's IO thread in
  `shouldInterceptRequest`. Domain rules (hosts files, domain lists, `||domain^`) block third-party
  requests only. URL rules with paths can also block a site's own ad scripts, and they honour `@@`
  exceptions, `$domain=` and `$third-party`. A built-in stylesheet hides common ad slots, and the
  lists add each site's own: domain-scoped `##` rules are indexed by host and injected as a
  document-start script, so a slot the request blocker emptied disappears before it paints. YouTube
  gets its own ad-stripping script. Per-site switch, custom lists, daily background refresh via
  `JobScheduler`.
- **Downloads.** Own resumable HTTP engine (Range/ETag) with a foreground service; finished files are
  published to `Downloads` through MediaStore. Pause/resume, retry, speed, notifications.
- **Welcome tour.** First launch shows a five-step tour with a hero shape that morphs as you swipe. Theme, colours, search engine and toolbar position apply to the real settings live. It is skipped when the app opens from a link, and Settings > About can replay it.
- **Passwords.** Sign-in and sign-up forms are detected by a script injected through `addWebMessageListener`; Eddy asks to save or update only after the sign-in succeeds. Passwords are AES-256-GCM encrypted with an Android Keystore key, autofill needs a tap and matches the exact origin, and the manager sits behind the device screen lock with `FLAG_SECURE`. Passwords import and export as Chrome-style CSV (`name,url,username,password,note`); export warns that the file is plain text.
- **Safety.** Certificate errors show a native page; proceeding requires an explicit confirmation and
  sub-resource errors are always cancelled. Background-triggered external-app launches are ignored.

## Known limitations

- WebView does not implement the Web Notifications API, so there is no per-site notification switch.
- `blob:` downloads and password autofill need a recent Android System WebView. On older ones Eddy says so and turns the password switches off.
- Element hiding covers the domain-scoped `##` and `#@#` rules of the enabled lists. Generic rules (no domain) and scriptlet or procedural rules (`#?#`, `#$#`) are ignored.
- The app is in English and Spanish. Other languages need a `res/values-<lang>/strings.xml` (and changelogs under `fastlane/metadata/android/<locale>/`).

## Privacy and legal

Eddy has no advertising, analytics or telemetry. The full text is in [PRIVACY.md](PRIVACY.md) and
[TERMS.md](TERMS.md); both mirror what the app shows under Settings > Legal.

## License

Licensed under the [Apache License 2.0](LICENSE).
