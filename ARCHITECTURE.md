# Architecture

All UI and logic live in the Kotlin Multiplatform module `shared/` (`com.muthuraj.cams`);
the platform apps are thin shells.

## shared/commonMain

- `net/`: `FrigateClient` (Ktor client: auth interceptor, login/profile/config/logout, silent
  re-login on 401, `mediaHeaders(url)` for the players), `UrlSelector` (home network probe with
  a short timeout and a sticky fallback to the remote URL), `RouteMonitor` (re-decides the route
  on network changes, in the foreground only), `Endpoints` (which host gets the cookie and which
  gets the extra header: only the remote host), `Cookies`, `ConnectFailure`.
- `data/`: `SessionStore` (credentials and token over `SecureStore`), `AppSettings` (theme,
  sound, card size, and the server config: saved values override the build defaults; the
  header is kept in `SecureStore`), `LaunchStrikes`.
- `live/`: `StreamMap` (camera → go2rtc grid/full stream; defaults to the camera name),
  `LiveStateMachine` + `LivePolicy` (retry/backoff, snapshot fallback), `LiveDriver`, `LiveView`,
  `SnapshotImage`, `VideoAspects` (learned video shapes, seeded from Frigate's detect size), and
  the expect `LivePlayer`.
- `recordings/`: the recordings API (`FrigateRecordings`), `RecordingsRepository` + `ChunkCache`,
  `VodMap` (wall clock ↔ VOD position), `Ranges`, `TimelineMath`, `Previews` /
  `PreviewClipCache` (scrub previews), `EventNav` (previous/next event), `PlaybackRecovery`,
  `TimeFormat`, and the expect `VodPlayer`.
- `events/`: tracked objects (`FrigateEvents` → `/api/events`), `EventsPager`, `EventFormat`.
- `log/`: `AppLog` (rolling file, shareable) and `LogRedactor` (secrets masked before writing).
- `ui/`: `App` (navigation with type-safe routes), `login/`, `settings/` (Settings and Server
  settings), `home/` (live grid and the Events tab), `events/`, `camera/` (camera screen:
  `PlaybackController`, `PlaybackArea`, `TimelineView`, `TimelinePanel`, `CameraEvents` sheet),
  `adaptive/` (phone / two-pane / tabletop layouts), `common/`, `theme/`.
- Generated: `CamsConfig` from the optional `local.properties` (task `:shared:generateCamsConfig`);
  every value is empty in a generic build.

## Platforms

- `androidMain`: ExoPlayer actuals (Media3, OkHttp data source, redirects off), OkHttp engine,
  `AndroidSecureStore` (AES-GCM with an Android Keystore key), dynamic color, network monitor,
  log sharing through a FileProvider.
- `iosMain`: AVPlayer actuals (UIKitView + AVPlayerLayer, header injection through
  `AVURLAssetHTTPHeaderFieldsKey`), Darwin engine, `KeychainSecureStore`, `MainViewController`,
  and debug-only launch hooks for simulator runs (`CAMS_DEBUG_*` environment variables).
- `androidApp/`: `MainActivity` and the manifest. A network security config is generated at
  build time (cleartext only for a baked-in plain-http LAN host, or everywhere in a generic
  build).
- `iosApp/`: the Xcode project. Its build phases run `:shared:embedAndSignAppleFrameworkForXcode`
  and `scripts/ats-lan-exception.sh` (the matching App Transport Security settings).

## Testing

- `./gradlew :shared:testAndroidHostTest` and `:shared:iosSimulatorArm64Test` run the common
  tests (state machines, timeline math, paging, redaction, settings) on the JVM and on
  Kotlin/Native.
- `tools/fake_frigate.py` serves a tiny fake Frigate for UI runs.
