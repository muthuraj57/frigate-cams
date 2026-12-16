# Cams

A native Android and iOS viewer for a [Frigate](https://frigate.video) NVR, built with Kotlin
Multiplatform and Compose Multiplatform: one shared UI, with each platform's own video player.

<p>
  <img src="docs/screenshots/login.png" width="240" alt="Login screen">
  <img src="docs/screenshots/server-settings.png" width="240" alt="Server settings">
  <img src="docs/screenshots/home-fake-server.png" width="240" alt="Camera grid with placeholder cameras">
</p>

<sub>Screenshots use the bundled fake server (`tools/fake_frigate.py`): placeholder pictures, no real cameras.</sub>

## Features

- **Live grid**: every camera as a live HLS tile (only visible tiles play), a snapshot fallback
  when a stream fails, and retries with backoff.
- **Camera screen**: the full stream, fullscreen/landscape, pinch/double-tap zoom, sound on or off,
  and a scrubbable **recordings timeline**. Drag, fling or pinch it (10 min … 24 h). It has a date
  picker, gap and motion bars, instant scrub previews from Frigate's preview clips, 1×/2×/4×
  playback, previous/next event buttons, and a way back to Live.
- **Events**: tracked objects (like Frigate's Explore) with crops, camera filter chips, a day
  picker and infinite scroll. Tap one to play the recording at that moment. The camera screen
  has an events sheet with peek, half and full heights.
- **Home network or remote**: the home network URL is used when it can be reached, otherwise
  the remote URL. This is decided again when the network changes (Wi-Fi ↔ cellular).
- **Optional extra request header** for the remote URL, e.g. to pass a Cloudflare WAF rule
  instead of a client certificate (iOS's AVPlayer can't present client certificates).
- **Sign-in** with a Frigate user. Credentials and the header are kept in the Android Keystore
  / iOS Keychain, and the app signs in again silently when the session token expires.
- Adaptive layouts (two panes on tablets and unfolded foldables), light/dark/system theme, a
  shareable app log (secrets redacted).

Android uses ExoPlayer (Media3); iOS uses AVPlayer.

## Install

### Android

Download `Cams.apk` from the [latest release](../../releases/latest) and open it on the phone
(allow installs from your browser or file manager when asked). Later releases install over it.
Release builds use the application id `com.muthuraj.cams.public` (iOS bundle id likewise), so
they never collide with a personal build of your own (`com.muthuraj.cams`, see below) on the
same phone.

### iPhone (SideStore)

Cams is not on the App Store. Releases include an **unsigned** `Cams.ipa` that you sideload with
[SideStore](https://sidestore.io), which signs it with your own (free) Apple ID:

1. **Set up SideStore once** (a computer is needed only for this step). Tools in this space
   change often, so follow the current guide at [sidestore.io](https://sidestore.io). In outline:
   install SideStore with the installer it recommends (this creates a pairing file), open
   SideStore, sign in with your Apple ID, and pick an *anisette* server in SideStore → Settings.
   The public default works; a self-hosted one is more reliable.
2. **Install Cams**: download `Cams.ipa` from the [latest release](../../releases/latest) on the
   iPhone (or AirDrop it and choose "Save to Files"), then go to SideStore → **My Apps** → **+**
   and pick the file.
3. **Refresh weekly**: a free Apple ID gives 7-day certificates. Open SideStore and tap
   **Refresh All** at least once every 7 days. Turn on SideStore's background refresh. If
   SideStore's own certificate lapses, you need the computer again.
4. **Update**: install a newer IPA the same way. It replaces the app and keeps the sign-in.

Notes: a free Apple ID allows 3 sideloaded apps (SideStore counts as one). On the home Wi-Fi,
iOS asks for **Local Network** access: allow it, or the app can't use the home network URL.
HEVC recordings made before Frigate had `ffmpeg.apple_compatibility: true` (tagged `hev1`) may
not play on an iPhone.

### First start

On the login screen, open **Server settings** and enter:

- **Remote URL**: the base URL the app uses from anywhere (see "Server setup" below), e.g.
  `https://frigate.example.com`.
- **Home network URL** (optional): the sidecar's LAN URL, e.g. `http://192.0.2.10:8972`. It is
  tried first with a short timeout. Before sending the session cookie over plain http, the app
  checks that the host looks like the sidecar: `/healthz` answers `ok`, `/` is 404, and
  `/api/version` is 401 without a token. Otherwise it uses the remote URL. With only a home
  network URL, a host that fails this check gets nothing ("Server not recognised").
- **Extra request header** (optional): a header name and value sent only to the remote URL.

Use https for the remote URL: the app asks for a second Save before it accepts a plain-http
one. Changing the server's address (scheme, host or port) later signs you out, so your session
and password are never sent to the new host.

Then sign in with your Frigate user. The app reads your cameras from the server
(`/api/profile` and `/api/config`; a user only sees their role's cameras). Each camera's live
stream is the go2rtc stream with the camera's name. That is what Frigate's go2rtc uses when the
restream is named after the camera.

## Server setup

1. **Frigate 0.18+** with authentication on, and a Frigate user for the app (the `viewer` role
   is enough).
2. **Live HLS sidecar.** Frigate's own API does not serve go2rtc's HLS. The app expects, on the
   same base URL as the API, `GET <base>/api/stream.m3u8?src=<go2rtc stream>` and the relative
   `hls/...` playlist and segment URLs that go2rtc's fMP4 HLS returns. A small nginx container
   on Frigate's Docker network does this. There is a complete example in
   [`docs/sidecar/nginx.conf`](docs/sidecar/nginx.conf) with a compose service in
   [`docs/sidecar/docker-compose.example.yml`](docs/sidecar/docker-compose.example.yml). It:
   - checks every live request with `auth_request` against Frigate's `/api/profile`
     (forwarding the `Cookie` / `Authorization` header), so only signed-in users get video;
   - proxies `/api/stream.m3u8` to go2rtc (`:1984/api/stream.m3u8?src=…&mp4`) for an
     allow-list of stream names, and `/api/hls/*` to go2rtc, retrying go2rtc's 404s while it
     waits for the first keyframe;
   - rewrites `hev1` to `hvc1` in `init.mp4` for iOS (AVPlayer only plays `hvc1`-tagged HEVC);
   - proxies `/api`, `/vod`, `/clips` and `/exports` to Frigate's authenticated port, and
     nothing else (no web UI over plain http);
   - never redirects (the players send the session cookie and header with every request).

   The sidecar's plain-http port is the app's **home network URL**. Remotely, put it behind your
   tunnel or reverse proxy (with https) and use that as the **remote URL**.
3. **Remote access** (optional): for example a Cloudflare tunnel to the sidecar. If the
   hostname is protected by Cloudflare Access/mTLS, add a WAF rule that also lets through
   requests that carry a secret header of your choice. Limit it to the `/api`, `/vod`, `/clips`
   and `/exports` paths, and ideally to your country. Enter that header in the app's Server
   settings.
4. **Recordings on iOS**: set `ffmpeg.apple_compatibility: true` in Frigate so HEVC recordings
   are tagged `hvc1`.

Generic builds (the releases) allow plain http so you can use a LAN URL. Use https for the
remote URL.

## Building

Requirements: JDK 17, the Android SDK (compileSdk 37), and Xcode 26 for iOS.

```sh
./gradlew :shared:testAndroidHostTest        # common unit tests on the JVM
./gradlew :shared:iosSimulatorArm64Test      # the same on iOS (Kotlin/Native)
./gradlew :androidApp:assembleDebug          # androidApp/build/outputs/apk/debug/
tools/build-ipa.sh --allow-unconfigured      # unsigned generic IPA → build/ios/Cams.ipa
```

iOS simulator (no Apple account needed):

```sh
cd iosApp && xcodebuild -project iosApp.xcodeproj -scheme iosApp -configuration Debug \
  -sdk iphonesimulator -destination 'platform=iOS Simulator,name=iPhone 17 Pro' \
  -derivedDataPath build/dd CODE_SIGN_IDENTITY=- CODE_SIGN_STYLE=Manual DEVELOPMENT_TEAM= build
```

To build for a device from Xcode, copy `iosApp/Local.xcconfig.sample` to `iosApp/Local.xcconfig`
and set your team.

`tools/fake_frigate.py` is a tiny fake server for UI work: `python3 tools/fake_frigate.py`, then
use `http://10.0.2.2:5099` from the Android emulator and sign in as `demo` / `demo`. Debug builds
allow http to it.

### Optional: prefilled personal builds (`local.properties`)

Builds without a server in `local.properties` are generic (app id `com.muthuraj.cams.public`,
plain http allowed to any host), and that is what CI publishes. For your own builds you can bake
in defaults:

```sh
cp local.properties.sample local.properties
```

Every key is optional (see the comments in [`local.properties.sample`](local.properties.sample)):
`cams.remoteUrl`, `cams.lanUrl`, `cams.headerName` / `cams.headerValue`, `cams.cameras` (order),
`cams.streams` (grid/full go2rtc stream per camera, for cameras whose streams aren't named
after the camera), and `cams.tags` (short camera tags for event cards). Values saved in the app
override them. They are compiled into the app, so **don't publish builds made with your
values**. Such a personal build keeps the app id `com.muthuraj.cams` and allows plain http only
to the host of a plain-http `cams.lanUrl` (none otherwise).

### Android release signing

Locally, create a keystore once and describe it in `keystore.properties` (both are gitignored):

```sh
keytool -genkeypair -keystore cams-release.jks -storetype PKCS12 -alias cams \
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Cams"
cat > keystore.properties <<'EOF'
storeFile=cams-release.jks
storePassword=…
keyAlias=cams
keyPassword=…
EOF
chmod 600 keystore.properties cams-release.jks
./gradlew :androidApp:assembleRelease        # androidApp/build/outputs/apk/release/androidApp-release.apk
```

Keep the keystore: updates must be signed with the same key. Without signing config, the release
APK is built unsigned.

### CI releases

[`.github/workflows/release.yml`](.github/workflows/release.yml) runs on every push to `main`
(docs-only changes are skipped) and on demand. It runs the unit tests, builds a signed release
APK on Ubuntu and an unsigned IPA on macOS, and publishes `Cams.apk`, `Cams-<version>.apk`,
`Cams.ipa` and `Cams-<version>.ipa` as a GitHub Release `v<version>`. Here `<version>` is
`cams.version` from `gradle.properties` plus the run number. Repository secrets:

| Secret | Value |
|---|---|
| `KEYSTORE_BASE64` | the release keystore, base64-encoded |
| `KEYSTORE_PASSWORD` | the keystore password |
| `KEY_ALIAS` | the key alias |
| `KEY_PASSWORD` | the key password |

## Project layout

See [ARCHITECTURE.md](ARCHITECTURE.md).

- `shared/`: KMP library with all UI and logic (`commonMain`), plus the platform players,
  secure storage and network monitors in `androidMain` / `iosMain`.
- `androidApp/`: thin Android app module.
- `iosApp/`: Xcode project; its build phase builds the Kotlin framework.
- `tools/`: `fake_frigate.py`, `make_icon.py` (app icon), `build-ipa.sh`.
- `docs/sidecar/`: example nginx sidecar for live HLS.

## License

[MIT](LICENSE)
