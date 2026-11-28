# HouseCast

Whole-house synchronized audio for Plex, using old Android phones as speakers.

Cast from Plexamp (or any app that can control Plexamp) to **HouseCast**, and every
room plays the same music at the same moment. Each room has an old phone
plugged into an amp, radio or Bluetooth speaker.

```
 Plexamp / DukeBoxarr / …        cast to "HouseCast"
            │
            ▼
 ┌──────────────── Docker host ─────────────────────────────┐
 │ housecast-plexamp   Plexamp headless (a real Plex player) │
 │      │ ALSA → raw PCM 48k/16/2                            │
 │      ▼ /snapfifo/plexamp                                  │
 │ housecast-snapserver  Snapcast: timestamps every 20 ms    │
 │      │                chunk with server time              │
 │      │ :1705 JSON-RPC                                     │
 │ housecast-admin   web admin + node API (FastAPI)          │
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

Needs a Linux Docker host on the same LAN as the phones, and **Plex Pass**
(Plexamp headless requires it).

```sh
cd server
cp .env.example .env      # set IPs; see below
docker compose build
```

### First start: claim Plexamp

1. Get a claim token from <https://plex.tv/claim>. It is valid for 4 minutes.
2. Put it in `.env` as `PLEXAMP_CLAIM_TOKEN=claim-…` and run `docker compose up -d`.
3. `docker logs -f housecast-plexamp` should show Plexamp signing in, then
   exiting. The restart policy starts it again, now signed in.
4. Remove the token from `.env`. The sign-in is kept in the `plexamp` volume.
5. Open `http://<plexamp container IP>:32500` (see `docker inspect housecast-plexamp`). Make sure the audio output is **default**
   (that's the ALSA device that feeds Snapcast) and pick your Plex library.

Then **HouseCast** shows up as a cast target in Plexamp.

### More than one Plex account (Plex Home members, friends)

Plex only shows a cast target to the account that owns it, so HouseCast runs
**one Plexamp per account**: `plexamp` and `plexamp-2` in the compose file.
Add more by copying the `plexamp-2` block. Each one writes its own Snapcast
stream (`HC_STREAMS`, e.g. `cd084=plexamp,1Family=plexamp-2`). A Snapcast
**meta stream called `HouseCast`** plays whichever of them is active, and
every zone listens to it, so the whole house plays whatever was cast, from
whichever account. When a second account starts playing, the admin pauses the
first one ("last play wins").

Claim each instance with a token generated **while signed in as that account**
(`PLEXAMP_CLAIM_TOKEN`, `PLEXAMP2_CLAIM_TOKEN`, ...). In the admin, a zone can
be pinned to one account's stream instead of `HouseCast`.

### Networking

Only **one fixed IP** is needed: `HC_SERVER_IP`. snapserver and the admin
share it (the admin runs in snapserver's network namespace), because phones
remember it. Plexamp takes a dynamic IP from the LAN network's pool; Plex
finds it by discovery, so its address can change freely. The LAN network is an
external macvlan network (`HC_LAN_NETWORK`, default `lan-vlan1`). On a simple
single-NIC host you can use `network_mode: host` instead.

| Service | Port | Used by |
|---|---|---|
| snapserver | 1704 | nodes: audio + clock sync |
| snapserver | 1705 / 1780 | admin (JSON-RPC); 1780 also serves Snapcast's own web UI if installed |
| admin | 8080 | you (web UI); nodes (API); advertised over mDNS as `_housecast._tcp` |
| plexamp | 32500 | Plexamp settings page and player API |

### Admin settings (`.env`)

| Var | Meaning |
|---|---|
| `HC_ADMIN_PASSWORD` | Turns on basic auth (user `admin`) for the web UI |
| `HC_NODE_TOKEN` | Nodes must send this token (set the same value in the app) |
| `HC_AUTO_APPROVE` | `true` lets new nodes play immediately |

## Node setup (each phone)

1. Install the APK from `android/` (`./gradlew assembleRelease`, or the debug build).
2. Open **HouseCast Node** and grant the microphone, Bluetooth and notification permissions.
3. Name it ("Garage"). Leave the server blank to find it automatically, or
   enter `http://<HC_SERVER_IP>:8080`.
4. Pick the Bluetooth speaker to keep connected, if any, then tap **Save & restart node**.
5. Tap **Allow running in background**.
6. In the admin page, **Approve** the node and put it in a zone.
7. With the phone right next to its speaker and the volume up, tap
   **Calibrate**, either in the app or in the admin.

Tips for old phones:

* Keep them on charge.
* Turn off "battery optimization" and any OEM "app killer" for HouseCast.
* Use a wired connection to the amp where you can. Aux has no hidden delay;
  Bluetooth needs calibration.

## Admin

`http://<HC_SERVER_IP>:8080`

* **Now playing:** current track, with previous / play-pause / next.
* **Pending approval:** new phones (and any other Snapcast client) are muted until approved.
* **Zones:** each zone plays one stream. Each node card shows:
  - name, volume and mute
  - delay offset
  - current output, live sync error, buffer, underruns, battery, Wi-Fi signal
  - **Calibrate**, **Identify** (beeps on that phone only), **Move to** zone, **Forget**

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

```sh
cd android && ./gradlew :controller:assembleRelease   # or :controller:assembleDebug
```

## Repo layout

```
server/
  docker-compose.yml, .env.example
  plexamp/      Plexamp headless image; ALSA → Snapcast FIFO
  snapserver/   Debian's snapserver + config (pcm, 1000 ms buffer)
  admin/        FastAPI admin + node API + web UI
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
* Plexamp headless is castable from Plexamp. Plex Web may not list it.
  DukeBoxarr can drive it through the Plex player API on :32500.
* One Plexamp = one stream. For independent zones (e.g. different music
  outside), add a second Plexamp container + FIFO + `source =` line, then
  pick the stream per zone in the admin.
* Remote **Calibrate** on Android 11+ needs the microphone in a foreground
  service. If the node was started at boot on Android 14+, open the app once
  (or calibrate from the app's own button).
* Automatic Bluetooth reconnect uses a hidden Android API: it works on most
  phones up to Android 12. Newer phones rely on the speaker's own auto-reconnect.
* Pausing in Plexamp stops the stream. Nodes play silence, then re-align
  instantly when it resumes (counted as one "underrun").

## License

GPL-3.0 (same as Snapcast).
