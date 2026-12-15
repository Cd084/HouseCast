# HouseCast

Whole-house synchronized audio for Plex and Spotify, using old Android phones as speakers.

Cast from Plexamp, Plex or [DukeBoxarr](https://github.com/Cd084/dukeboxarr) to **HouseCast**, signed in as anyone in
your Plex Home, or pick **HouseCast** as a speaker in any Spotify app, and every room plays the same
music at the same moment. Each room has an old phone plugged into an amp, radio or Bluetooth speaker.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/house-dark.svg">
  <img alt="A house cut-away: Plexamp, DukeBoxarr or a Spotify app casts to the HouseCast server in the basement, next to the Plex server. HouseCast sends one synced stream over Wi-Fi to an old phone in each room: wired to amps and speakers in the kitchen, living room, office and rec room, and over Bluetooth to a speaker in the bedroom, a jobsite radio in the garage and a speaker in the backyard." src="docs/house-light.svg">
</picture>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/admin-dark.png">
  <img alt="The HouseCast admin page: Spotify on the speakers with the Plex player paused, a phone waiting for approval, and two zones of phones with volume, delay, battery and charger-plug controls" src="docs/screenshots/admin-light.png">
</picture>

<sub>The web admin: what's playing and who cast it (here Spotify took over from Plex, which paused), a new phone waiting for approval, and each room's phone with its volume, sync, battery and smart-plug charging. The Garage card shows a charger warning.</sub>

**Under the hood:**

```
 Plexamp / Plex / DukeBoxarr (any Plex Home user)   Spotify app (Premium)
            │ Plex Companion API :32500-32507        │ Spotify Connect
            ▼ (one port per Home user)               ▼ (mDNS)
 ┌──────────────── Docker host ─────────────────────────────┐
 │ housecast-admin   built-in Plex player + librespot +      │
 │      │            web admin + node API (FastAPI)          │
 │      │ last cast wins → raw PCM 48k/16/2 → /snapfifo/...   │
 │      ▼                                                    │
 │ housecast-snapserver  Snapcast: timestamps every 20 ms    │
 │                       chunk with server time              │
 └──────┼────────────────────────────────────────────────────┘
        │ :1704 TCP (audio + clock sync)   :8080 HTTP (register/heartbeat)
   ┌────┴──────┬────────────┬───────────────┬──────────────┐
 Living room  Sitting room  Garage          Backyard       Bedroom
 phone→amp    phone→amp     phone→BT Dewalt phone→amp      phone→radio
```

## How the sync works

* **One clock.** Every node measures the offset between its clock and the
  server's with NTP-style round trips: a burst at connect, then once a second.
  It keeps the fastest third of the last 100 samples (Wi-Fi delay is
  asymmetric when slow) and takes their median. Measured on LAN: under 0.1 ms jitter.
* **Play at a time, not "as soon as possible".** Each 20 ms chunk is stamped
  with server time *T*. Every node plays it at *T + buffer − latency*, where
  buffer is the same 1 s for everyone, so each node holds about 1 s of audio in hand.
* **Know when sound actually comes out.** Before writing each 10 ms block, the
  node asks Android (`AudioTrack.getTimestamp`) when that block will reach the
  speaker, and compares that with when it *should* be heard.
* **Correct continuously.**
  - *Drift* (the phone's sound-card crystal runs a few hundred ppm fast or
    slow): drop or repeat a single frame here and there, at most ~0.8% and
    inaudible, until the error is back under 0.15 ms.
  - *Disruptions* (start-up, Wi-Fi dropouts, lost chunks): jump straight back
    into alignment by skipping late audio or inserting silence.
* **Hidden delay** (Bluetooth adds 100–300 ms that Android often doesn't report):
  per-node, per-output **latency offset**. Measure it automatically with **Calibrate**:
  the phone plays chirps and listens with its own mic. Or set it by ear in the admin.
  The admin stores one offset per output (e.g. `wired` and `bt:<speaker MAC>`)
  and switches automatically when the phone's output changes.

The server side is stock [Snapcast](https://github.com/badaix/snapcast). The
Android node is our own Snapcast client written for this job:

* starts on boot
* keeps Wi-Fi and the CPU awake
* registers with the admin
* reconnects Bluetooth
* calibrates its delay
* runs on Android 5.0+

Any other Snapcast client, such as Snapdroid or `snapclient` on a Pi, can join too and be approved in the admin.

Simulated results ([SyncEngineTest](android/app/src/test/java/ca/housecast/node/snap/SyncEngineTest.kt)):
every frame stays within ±0.4 ms of target with a ±300 ppm sound card and
±0.5 ms timestamp jitter, and it recovers cleanly from a 300 ms network gap.

## Server setup

Needs a Linux Docker host on the same LAN as the phones, and the **Plex token
of your Plex Home admin** ([how to find it](https://support.plex.tv/articles/204059436)).
No Plex Pass needed.

The server images are built by GitHub Actions and published to GitHub
Container Registry (`ghcr.io/cd084/housecast-admin`, `…/housecast-snapserver`),
so you deploy straight from this repo. Nothing to build.

**Portainer (recommended):** Stacks → Add stack → **Repository**
* Repository URL `https://github.com/Cd084/HouseCast`, reference `refs/heads/main`
* Compose path `server/docker-compose.yml`
* Environment variables: see `server/.env.example` (at least `HC_SERVER_IP`
  and `HC_PLEX_TOKEN`)
* **GitOps updates** on, mechanism **Webhook**, with **Re-pull image** enabled.
  Copy the webhook URL into the stack variable `HC_REDEPLOY_WEBHOOK`.
  Every 5 minutes the HouseCast server asks GitHub for the newest successful
  image build. If it's newer than what's running, the server calls the webhook
  and Portainer pulls the new images and redeploys. This waits for the images
  to finish building, so it never redeploys onto old images. Polling mode
  works too, if your Portainer's polling is reliable (it isn't on every install).

**Plain Docker Compose:**

```sh
git clone https://github.com/Cd084/HouseCast && cd HouseCast/server
cp .env.example .env      # set HC_SERVER_IP and HC_PLEX_TOKEN
docker compose pull && docker compose up -d
# later, to update: git pull && docker compose pull && docker compose up -d
```

**Moving or rebuilding the server:** in the admin, **Download backup** first; after the new install is up, **Restore from file…**. Nodes come back approved, with their calibrations and plugs.

To build the images yourself instead:
`docker compose -f docker-compose.yml -f docker-compose.build.yml up -d --build`.

### Who can cast: everyone in your Plex Home

Plex only offers a cast target to the account that owns it. So the admin
registers its built-in player with plex.tv **once per Plex Home user**,
using the admin token the same way "Switch Home User" does. Each user gets
their own device entry and port (32500, 32501, ...), all driving the one
audio engine. Nothing changes in anyone's Plex account, and managed users
(kids) keep their restrictions: the player fetches music with the token of
whoever cast.

* **Last cast wins:** whoever casts most recently takes over the speakers.
* New Home users are picked up within an hour (registration refreshes hourly)
  or on restart.
* `HC_PLEX_USERS=Kids,Alex` limits it to some users.
* PIN-protected users need their PIN in `HC_PLEX_PINS=Alex=1234`.
* Friends outside your Home can't be offered the player (Plex has no way to
  get their token without them signing in).
* Up to 8 users by default (`HC_PLAYER_PORTS`).

The admin page shows which users the player is registered for.

### Spotify Connect

HouseCast is also a **Spotify Connect speaker**: open Spotify on any phone or
computer on the same network, tap the devices icon and pick **HouseCast**.
It uses [librespot](https://github.com/librespot-org/librespot) (built into
the admin image), so it works with any Spotify account, but Spotify only
allows Connect playback with **Premium**.

* **Last cast wins, across Plex and Spotify.** Starting Spotify pauses the
  Plex player (Plexamp shows it paused; press play there to take the speakers
  back). Casting from Plex, or pressing play on it, drops the Spotify session,
  so the Spotify app no longer shows HouseCast as playing.
* Several Spotify users: the most recent one to pick HouseCast takes over.
* The device is found over mDNS, so phones must be on the same LAN/VLAN as
  `HC_SERVER_IP`. After someone has used it once, their login is remembered
  (`/data/spotify`), so it also shows up for them from other networks.
* Volume: the Spotify app's slider controls HouseCast's Spotify volume
  (starting at `HC_SPOTIFY_VOLUME`); room volumes still apply on top.
* The admin page shows what Spotify is playing and who cast it, with a stop
  button. Turn it off with `HC_SPOTIFY=false`.

### Networking

Only **one fixed IP** is needed: `HC_SERVER_IP`. snapserver and the admin
share it (the admin runs in snapserver's network namespace), because phones
and Plex remember it. The LAN network is an
external macvlan network (`HC_LAN_NETWORK`, default `lan`). On a simple
single-NIC host you can use `network_mode: host` instead.

| Service | Port | Used by |
|---|---|---|
| snapserver | 1704 | nodes: audio + clock sync |
| snapserver | 1705 / 1780 | admin (JSON-RPC); 1780 also serves Snapcast's own web UI if installed |
| admin | 8080 | you (web UI); nodes (API); advertised over mDNS as `_housecast._tcp` |
| admin | 32500-32507 | Plex player API, one port per Plex Home user |
| admin | 5353/udp + `HC_SPOTIFY_ZEROCONF_PORT` (random by default) | Spotify Connect discovery |

### Admin settings (`.env`)

| Var | Meaning |
|---|---|
| `HC_PLEX_TOKEN` | Plex Home admin token; registers the player for every Home user |
| `HC_PLEX_USERS` / `HC_PLEX_PINS` | Limit to some Home users / PINs for protected users |
| `HC_SPOTIFY` | `false` turns off the Spotify Connect speaker (default on) |
| `HC_SPOTIFY_NAME` | Name shown in Spotify (default: `HC_PLAYER_NAME`) |
| `HC_SPOTIFY_BITRATE` / `HC_SPOTIFY_VOLUME` | 96/160/320 kbit/s (default 320) / starting volume 0-100 (default 100) |
| `HC_SPOTIFY_ZEROCONF_PORT` | Fixed port for Spotify's discovery handshake (default random) |
| `HC_HA_URL` / `HC_HA_TOKEN` | Home Assistant for battery care (charger smart plugs) |
| `HC_CHARGE_LOW` / `HC_CHARGE_HIGH` | Plug on / off thresholds, default 40 / 80 % |
| `HC_ADMIN_PASSWORD` | Turns on basic auth (user `admin`) for the web UI |
| `HC_NODE_TOKEN` | Nodes must send this token (set the same value in the app) |
| `HC_AUTO_APPROVE` | `true` lets new nodes play immediately |

## Node setup (each phone)

1. On the phone, open `http://<HC_SERVER_IP>:8080/apk` and install **housecast-node.apk**
   (allow installs from the browser when Android asks). The server keeps the
   latest release from GitHub there; it's also attached to each
   [GitHub Release](https://github.com/Cd084/HouseCast/releases).
2. Open **HouseCast Node** and grant the microphone, Bluetooth and notification permissions.
3. Name it ("Garage"). Leave the server blank to find it automatically, or
   enter `http://<HC_SERVER_IP>:8080`.
4. Pick the Bluetooth speaker to keep connected, if any, then tap **Save & restart node**.
5. Tap **Allow running in background**.
6. In the admin page, **Approve** the node and put it in a zone.
7. With the phone right next to its speaker and the volume up, tap
   **Calibrate**, either in the app or in the admin.

Tips for old phones:

* Keep them on charge, but not at 100% all the time (see [Battery care](#battery-care-home-assistant)).
* Turn off "battery optimization" and any OEM "app killer" for HouseCast.
* Leave **Quiet phone** on (default): the app holds ringer, notification,
  alarm and system volumes at 0. Tap **Allow Do Not Disturb access** once so it
  can also turn on Do Not Disturb with only media allowed; the admin shows 🔕
  per node. Removing the SIM and signing out of accounts you don't need helps too.
* Use a wired connection to the amp where you can. Aux has no hidden delay;
  Bluetooth needs calibration.

### Bluetooth speakers

A node can play through a Bluetooth speaker or radio instead of a cable.

**Setup**

1. Pair the speaker with the phone in Android's Bluetooth settings.
2. In HouseCast Node, pick it under **Bluetooth speaker to keep connected**,
   then tap **Save & restart node**.
3. With the speaker connected and playing, tap **Calibrate** (in the app or
   the admin). Bluetooth adds 100–300 ms of delay that Android doesn't
   report, so without this that room plays behind the others.

**What the node does by itself**

* **Moves the audio when the output changes.** When the speaker connects or
  disconnects, or a cable is plugged in or out, the node reopens its audio
  output aimed at the right place. Many phones, Android 8 especially, would
  otherwise leave the audio on the phone speaker when Bluetooth connects.
  You hear a short blip at the switch.
* **Turns the volume back up.** Android keeps a separate media volume for
  each output, so a Bluetooth speaker comes back at whatever level it last
  had. The node sets full volume again on every switch; use the amp or
  speaker's own volume, or the admin slider.
* **Uses the right delay.** The admin keeps one delay offset per output
  (`bt:<speaker>`, `wired`, `speaker`) and switches to it automatically.
* **Reconnects the speaker** when it drops: switched off, out of range, or
  grabbed by someone's phone. It retries every 20 seconds. This uses a
  hidden Android API that works on most phones up to Android 12. On newer
  phones it relies on the speaker's own auto-reconnect.

**If it doesn't play through the speaker**

* Check the admin card: it shows the current output ("via BT001"). If it
  says Phone speaker, Bluetooth isn't connected for media.
* Turn the speaker off and on, or Bluetooth off and on, on the phone. The
  node follows the reconnect.
* In Android's Bluetooth settings for the speaker, make sure **Media audio**
  is enabled, not just calls.
* Turn off the speaker's **auto power-off**, if it has one. Some speakers
  switch off after a few minutes of silence, for example while HouseCast is
  paused.
* Bluetooth and 2.4 GHz Wi-Fi share the same radio on many old phones.
  If the audio stutters, put the phone on 5 GHz Wi-Fi.

## Battery care (Home Assistant)

Phones that sit on a charger at 100% for years swell their batteries. If you
use [Home Assistant](https://www.home-assistant.io/), HouseCast can switch each
phone's charger on and off through a smart plug. Put the charger on a plug that
Home Assistant controls, set `HC_HA_URL` and `HC_HA_TOKEN` (a long-lived access
token), and pick the plug on each node's card in the admin (**Charger plug**).
The admin then:

* turns the plug **off** when the phone reaches `HC_CHARGE_HIGH` (default 80%)
* turns it back **on** at `HC_CHARGE_LOW` (default 40%)
* turns it **on** if the phone stops reporting (offline, app killed), so a
  phone never runs flat because HouseCast lost track of it
* handles several phones sharing one plug: off only when all are full, on
  when any is low

**When something goes wrong** the node card shows a red warning, and Home
Assistant gets a notification ("HouseCast charger problem"). The notification
clears itself once the problem is fixed. Warnings are raised when:

* the plug is **unavailable** in Home Assistant (dead, unplugged, off Wi-Fi)
* the plug is **on but the phone isn't charging** for 3 minutes (dead
  charger, cable or plug relay)
* a phone is **on battery at 20% or less**

**Worn batteries.** Old phones' batteries can show a healthy percentage yet
sag under load. Off the charger they brown out, and they can get stuck
rebooting until power comes back. Each card shows the battery's voltage,
temperature and health, and flags a battery that looks worn. For such a
phone, set the charging mode to **Always on (weak battery)**. Its plug then
stays on, and you still get the warnings above if the plug or charger fails.
Better still, replace the battery or use a phone that holds a charge.

Many phones also have a built-in limit (Samsung: Settings > Battery >
Protect battery, 85%), which needs no plug.

**Which smart plugs.** Any plug that shows up in Home Assistant as a switch
(a `switch.` entity) works; the **Charger plug** picker lists them. We've
tested with several TP-Link Kasa smart plugs, using Home Assistant's
[TP-Link Smart Home](https://www.home-assistant.io/integrations/tplink/)
integration. Plugs that work locally, without a cloud account, are the best
fit, so charging keeps working when the internet is down.

## Admin

`http://<HC_SERVER_IP>:8080`

* **Now playing:** current track, with previous / play-pause / next.
* **Pending approval:** new phones (and any other Snapcast client) are muted until approved.
* **Zones:** each zone plays one stream. Each node card shows:
  - name, volume and mute
  - delay offset
  - current output, live sync error, buffer, underruns, battery, Wi-Fi signal
  - **Calibrate**, **Identify** (beeps on that phone only), **Move to** zone, **Forget**
* **Backup & restore:** **Download backup** saves one JSON file with every node (approval, name, delay calibrations, volume), charger plugs and zone settings. **Restore from file…** puts them all back, for example after rebuilding the server. Phones keep their node IDs, so they reconnect and are recognised. Before a restore, the current settings are saved to `before-restore.json` in the data volume, in case the wrong file was picked. Same thing from a script: `GET /api/backup` and `POST /api/restore` with the file as the body.

## HouseCast Remote (Android admin app)

`android/controller` is a separate app for your own phone (Android 8+). It
does everything the web admin does, from your pocket:

* now playing with album art and previous / play-pause / next
* approve, rename, revoke and forget nodes
* per-node volume, mute and delay offset (±1 / ±10 ms steps)
* zones: rename, mute, pick the stream, move nodes between zones or split them out
* Calibrate, Identify and Reconnect Bluetooth on any node
* live stats per node: output, sync error, buffer, battery, Wi-Fi

On first start, tap **Find automatically** (mDNS) or enter `http://<HC_SERVER_IP>:8080`.
If `HC_ADMIN_PASSWORD` is set, also enter user `admin` and that password.
It polls the server every 2 s while it's on screen and nothing when it's in the background.

Install it from `http://<HC_SERVER_IP>:8080/apk` (housecast-remote.apk) or the
GitHub Release.

## Updates and releases

* **Server:** every push to `main` that touches `server/` builds new images
  (GitHub Actions → ghcr.io). Portainer's GitOps polling (or
  `docker compose pull && up -d`) deploys them.
* **Android apps:** pushing a version tag builds signed release APKs and
  attaches them to a GitHub Release:

  ```sh
  git tag v0.3.0 && git push origin v0.3.0
  ```

  The HouseCast server checks the latest release every 6 hours (or **Check
  now** at the bottom of the admin page) and keeps the APKs. Then:
  - each **node** shows an "Update available" notification; tap it and
    confirm Android's install screen. The admin lists every node's app version
    and has an **Update** button that re-sends the prompt;
  - **HouseCast Remote** shows an update banner.

  Android only lets the user confirm installs, so someone has to tap
  **Install** on each phone. Versions come from the tag: `vX.Y.Z` →
  versionCode `X*10000 + Y*100 + Z`.
* **Signing:** release APKs are signed in CI with the key in the repository
  secrets `HC_KEYSTORE_B64` (base64 of the keystore) and
  `HC_KEYSTORE_PASSWORD` (key alias `housecast`). Keep a backup of that
  keystore: Android refuses updates signed with a different key (you'd have
  to uninstall first). Local debug builds are signed differently and can't be
  updated in place by release builds.

## Repo layout

```
.github/workflows/
  server-images.yml   server images → ghcr.io on every push to main
  android.yml         tests + debug builds; vX.Y.Z tags → signed APKs on a GitHub Release
server/
  docker-compose.yml, .env.example
  docker-compose.build.yml   override to build the images locally
  snapserver/   Debian's snapserver + config (pcm, 1000 ms buffer)
  admin/        FastAPI admin + node API + web UI + built-in Plex player
                (app/plexplayer.py: Plex Companion player, ffmpeg → FIFO;
                 app/spotify.py: Spotify Connect via librespot → FIFO;
                 app/output.py: the shared FIFO, last cast wins;
                 app/updates.py: mirrors the latest GitHub Release APKs;
                 app/charger.py: Home Assistant smart-plug battery care)
android/controller/  HouseCast Remote: admin app (Compose, minSdk 26)
android/        HouseCast Node (Kotlin, no AndroidX, minSdk 21)
  …/snap/SyncEngine.kt    the sync/drift-correction logic (pure, unit-tested)
  …/snap/SyncPlayer.kt    AudioTrack driver + presentation timestamps
  …/snap/SnapClient.kt    Snapcast protocol v2 client
  …/snap/TimeSync.kt      clock offset estimator
  …/Calibrator.kt         mic-based delay measurement
  …/NodeService.kt        foreground service; ties it all together
```

## Testing

```sh
# Sync engine simulation + protocol (no server needed)
cd android && ./gradlew :app:testDebugUnitTest
# Against a real snapserver with a source playing
HC_SNAPSERVER=host:1704 ./gradlew :app:testDebugUnitTest
```

## Known limits / to do

* Only the **pcm** codec is decoded on the node (about 1.5 Mbit/s per node; fine on
  home Wi-Fi). FLAC/Opus would need MediaCodec work.
* Castable from Plexamp and the Plex mobile apps. Plex Web (https) may not be
  able to reach a plain-http LAN player.
* One player = one stream: the whole house plays the same thing. Other sources
  can be added as extra FIFOs in `HC_STREAMS` and picked per zone in the admin.
* Pause / skip take about a second to be heard (the Snapcast buffer).
* Remote **Calibrate** on Android 11+ needs the microphone in a foreground
  service. If the node was started at boot on Android 14+, open the app once
  (or calibrate from the app's own button).
* Automatic Bluetooth reconnect uses a hidden Android API: it works on most
  phones up to Android 12. Newer phones rely on the speaker's own auto-reconnect
  (see [Bluetooth speakers](#bluetooth-speakers)).
* Pausing stops the stream. Nodes play silence, then re-align
  instantly when it resumes (counted as one "underrun").

## Related projects

* **[DukeBoxarr](https://github.com/Cd084/dukeboxarr)**: an old-school touch-screen jukebox for a Plex
  music library. Pick HouseCast as its Plex player and the jukebox plays in
  every room.

## License

GPL-3.0 (same as Snapcast).
