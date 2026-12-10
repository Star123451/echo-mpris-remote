# Echo Music Remote

**v0.1 beta** · Experimental pre-release

Echo Music Remote controls playback on a Linux desktop from an Android 11 or newer device. The landscape screen is designed for the first-generation Echo Show 5 at 960 × 480. The desktop bridge reads MPRIS on the user’s D-Bus session and sends track metadata, artwork, and playback events over the tailnet.

**NOTE**: windows support isn't something I am planning, I HATE windows...

![Echo Music Remote on an Echo Show 5, switching themes and demo tracks](docs/echo-music-remote-demo.gif)

## 1. Download the beta and install Tailscale on both devices

In the GitHub **Releases** tab, open **v0.1** and expand **Assets**:

- **Echo:** download `echo-mpris-remote-v0.1.apk`. The device must already be running Android 11 or newer and support ordinary APK installation. Stock Echo firmware support is not claimed.
- **Main Linux computer:** download `echo-mpris-bridge-v0.1-linux-amd64.tar.gz` (x86-64). It contains the bridge, systemd user service, and `install-bridge.sh` helper.
- **Optional:** grab `echo-mpris-navidrome-v0.1.zip` for Chromium browsers and `SHA256SUMS` for checking downloads with `sha256sum --check --ignore-missing SHA256SUMS`.

1. On your **main Linux computer**, follow the [official Linux install guide](https://tailscale.com/docs/install/linux). Run `sudo tailscale up` and open the sign-in URL if prompted. This should be the computer actually playing music.
2. On the **Echo**, install [Tailscale for Android](https://tailscale.com/download/android) through its official download page. Follow the [Android install guide](https://tailscale.com/docs/install/android) if needed. Open it, sign into the **same tailnet** as your computer, and accept Android’s VPN prompt. Make sure both devices show as connected before continuing.

**NOTE**: It was VERY painful for me to get tailscale logged in on my echo show as it auto-defaults to landscape mode in the tailscale app (which makes it impossible to press the button to login. All I did was find a random screen rotation app... good luck...)

**NOTE 2**: Android loves to eat ram and that means tailscale likes to disconnect after a period of time, if it's stuck on reconnecting to tailscale just reopen the tailscale app and turn it back on :p

## 2. Install the helper on your main computer

From the directory where you downloaded the archive, run this **as your desktop user** (not with sudo):

```sh
mkdir -p echo-mpris-bridge-v0.1
tar -xzf echo-mpris-bridge-v0.1-linux-amd64.tar.gz -C echo-mpris-bridge-v0.1
cd echo-mpris-bridge-v0.1
./install-bridge.sh
```

The installer copies the bridge to `~/.local/bin` and enables a systemd user service. The bridge runs in the same D-Bus session as your MPRIS players and listens only on `127.0.0.1:8765`. FFmpeg is optional for embedded artwork. If building from source, use `./packaging/install-bridge.sh dist/echo-mpris-bridge` after building.

Check `tailscale serve status` first: if you already use port 8443 for a different service, choose an unused port instead. Then expose the bridge **only to your tailnet** with [Tailscale Serve](https://tailscale.com/docs/reference/tailscale-cli/serve):

```sh
sudo tailscale serve --bg --https=8443 http://127.0.0.1:8765
tailscale serve status
~/.local/bin/echo-mpris-bridge token
```

Use the full HTTPS URL printed by Serve, including its port. If prompted, follow Tailscale’s steps to enable HTTPS for your tailnet; [HTTPS certificate issuance](https://tailscale.com/docs/how-to/set-up-https-certificates) publishes the node’s DNS name in public certificate transparency logs. **Do not use Funnel or port forwarding.** Treat the pairing token like a password and don't post it.

## 3. Install and pair Echo Music Remote

1. Install the v0.1 APK using the Echo’s supported Android installation method. If you've already authorized USB debugging and the Echo is your only USB ADB device, run `adb -d install -r echo-mpris-remote-v0.1.apk` from the APK download directory. In-place updates require the same signing certificate.
2. Open **Echo Music Remote**. Enter the exact HTTPS URL and the desktop pairing token from step 2.
3. Play a track on Linux. Tap the source name to choose a player or return to **Auto**. Tap the sliders icon to change **Appearance** or open **Connection**.

To revoke a token, run `~/.local/bin/echo-mpris-bridge rotate-token` and `systemctl --user restart echo-mpris-bridge.service`. Enter the new token under **Appearance → Connection** on each display.

## Navidrome in Chromium-based browsers (yes i use navidrome, crazy huh)

Some Navidrome tracks appear in Chromium’s MPRIS session as a page title, site icon, and zero-length timeline. The included adapter publishes the actual track title, artist, album, cover, and timeline from the active web player. It resolves the cover in the signed-in tab so the Echo needs only its desktop pairing token.

1. In Chromium, open `chrome://extensions/` and enable **Developer mode**.
2. Choose **Load unpacked** and select this checkout’s `browser` directory.
3. Open the Navidrome tab and select **Echo Music Remote — Navidrome** from Chromium’s extensions menu. Click **Enable on this site** and grant the requested site access.
4. Play a track. Check that the Echo receives its cover and that the elapsed time advances. After changing the extension files, reload the extension and the Navidrome tab.

For other players, the bridge accepts MPRIS local files, HTTP(S) images, and inline image data. If a player on your private network supplies an artwork URL directly, add `-art-host HOSTNAME` to the bridge’s user service command to allow that specific origin. The bridge uses a neutral tile when the player supplies no usable image.

## Build

Use Go 1.24 or newer, JDK 17 or 21, and Android SDK Platform 36 with Build Tools 36.0.0. The Gradle wrapper pins the Android build tooling.

```sh
mkdir -p dist
go test -race ./...
go vet ./...
CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o dist/echo-mpris-bridge ./bridge
./gradlew :app:testReleaseUnitTest :app:assembleRelease :app:lintRelease
```

Align and sign `app/build/outputs/apk/release/app-release-unsigned.apk` with `zipalign` and `apksigner` from Build Tools 36.0.0. Keep the same signing key for APK updates. Keep keys and passwords out of source control and downloadable assets. Bundled font licenses are under `app/src/main/assets/fonts/`.

## Diagnostics

```sh
playerctl --list-all
playerctl metadata --format '{{playerName}} {{status}} {{title}} {{mpris:length}}'
systemctl --user status echo-mpris-bridge
journalctl --user -u echo-mpris-bridge -n 30
```

On an ADB-connected Echo, `adb -d shell wm size` and `adb -d shell wm density` report the display geometry. Use `adb -d exec-out screencap -p > echo-show.png` to inspect the actual layout.

The authenticated API exposes `GET /v1/state`, `GET /v1/events` (server-sent events), `GET /v1/art/{id}`, and `POST /v1/control`. Playback snapshots give the current position and how many milliseconds the client can continue advancing it before receiving a fresh reading. Commands carry the displayed player and track identifiers so a stale tap is rejected. All requests use the pairing token as an `Authorization: Bearer` header.
