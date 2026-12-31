# TAK Beacon

**Download the TAK Beacon 1.4.10 ATAK plugin** (pick the one matching your ATAK-CIV version, sideload, then load it in ATAK's Plugins manager):

- **ATAK-CIV 5.6:** https://github.com/cfd2474/TAK_Beacon/releases/download/v1.4.10/ATAK-Plugin-TAKBeacon-1.4.10--5.6.0-civ-release.apk
- **ATAK-CIV 5.7:** https://github.com/cfd2474/TAK_Beacon/releases/download/v1.4.10/ATAK-Plugin-TAKBeacon-1.4.10--5.7.0-civ-release.apk
- **ATAK-CIV 5.8:** https://github.com/cfd2474/TAK_Beacon/releases/download/v1.4.10/ATAK-Plugin-TAKBeacon-1.4.10--5.8.0-civ-release.apk
- **ATAK-CIV 5.9:** https://github.com/cfd2474/TAK_Beacon/releases/download/v1.4.10/ATAK-Plugin-TAKBeacon-1.4.10--5.9.0-civ-release.apk

**Standalone app, no ATAK:** `TAKBeacon-app-1.4.10.apk` on the [v1.4.10 release page](https://github.com/cfd2474/TAK_Beacon/releases/tag/v1.4.10) (the same Play-signed app the plugin installs; Android 8+)

All releases: https://github.com/cfd2474/TAK_Beacon/releases

The plugin installs the TAK Beacon app for you. User guide: [plugins/TAKBeacon/docs/USER_GUIDE.md](plugins/TAKBeacon/docs/USER_GUIDE.md) · **User manual with screenshots (PDF): [docs/TAK_Beacon_User_Manual.pdf](docs/TAK_Beacon_User_Manual.pdf)**

A lightweight position beacon for the TAK ecosystem, plus an ATAK plugin that
installs and drives it.

| Part | Path | Status |
|---|---|---|
| **TAK Beacon app** (`com.taksolutions.takbeacon`) | [tracker/](tracker/) | v1.4.10 (Play App Signing) |
| **ATAK plugin** (`com.taksolutions.takbeacon.plugin`) | [plugins/TAKBeacon/](plugins/TAKBeacon/) | v1.4.10: signed by tak.gov for ATAK-CIV 5.6.0 / 5.7.0 / 5.8.0 / 5.9.0 |
| Icons | [branding/](branding/) | `python -I branding/make_icons.py` regenerates every size |

## The app

- **PLI** to any number of TAK servers over TLS (client certificates) or TCP,
  on an interval you choose, with battery, course and speed.
- **Enrollment** via TAK certificate enrollment on port 8446 (TAK Server and
  OpenTAKServer). Supports QR codes (`tak://…/enroll`, `takbeacon://enroll`, and
  `Name,host,port,ssl`), deep links, data packages (`.zip` with `.pref` and
  `.p12`), and manual entry. Server certificates the device doesn't recognise
  are shown by fingerprint for the user to trust once.
- **Emergencies:** 911 / Ring the Bell / In Contact, sent with a hold-to-send
  button or by pressing a volume key 5 times (works with the screen off).
  Cancel is supported. An MDM can turn emergencies off (`emergency_enabled`).
- **ATAK integration** ([docs/bridge-protocol.md](docs/bridge-protocol.md)): the
  plugin can push ATAK's server, certificates and identity, start and stop
  tracking, and pause the beacon while ATAK is running. The plugin sends
  certificates only to a genuine TAK Beacon, and a new server from ATAK is
  always shown for approval.
- Team colour and role, DD/DD MM.MMM/DMS/MGRS, an OpenStreetMap map with a
  heading arrow, a dark mode and a full-screen view, kiosk lock, and start on boot.
- **Location accuracy limit:** positions less accurate than a set limit (50 m by
  default) are not reported; GPS or network, whichever is accurate enough.
  Emergencies always go out. Can be set by MDM.
- **Other users on the map:** the TAK users the server shares, in team colours
  with callsign and heading; tap one for distance and bearing, or to message
  them. Can be turned off (also by MDM).
- **Satellite-ready** (T-Mobile T-Satellite / Android constrained satellite
  networks), on by default: slower reporting and no map tiles over satellite,
  emergencies always sent; can be turned off.
- **UDP broadcast** (off by default): CoT over UDP to ATAK's SA multicast
  `239.2.3.1:6969` or any host:port, for mesh and serverless use.
- **PIN lock**: freezes the beacon's on/off, settings and servers (emergencies still work); asks to run without battery restrictions; start on boot also starts it whenever the app opens.
- **Reliable delivery:** emergency alerts and cancels are queued ahead of
  position reports and never dropped behind them; while offline only the newest
  position is kept. A server that keeps rejecting the device's certificate is
  paused after five attempts (shown with a Retry button) instead of being
  retried forever, which could get the phone banned by TAK Server's fail2ban.
- **Adaptive reporting** (opt-in): reports by movement, from every 3 minutes
  when still to every 5 seconds at speed, at once when movement starts or the
  vehicle turns; longer on low battery; never faster than satellite allows.
- **TAK chat:** receives direct, All Chat Rooms and team messages while the
  beacon is connected, with notifications, quick and inline replies, and
  delivered/read receipts; read only while locked. Works with **Android Auto**
  (messages read aloud, voice reply).
- **Priority alerts:** keywords you choose turn a matching message into an
  alarm at full volume (even on silent) until acknowledged, up to 2 minutes.
- **Map symbol** (CoT type: ground unit, vehicle, aircraft, boat) and UDP
  broadcast **only when no server is connected**.
- **MDM managed configuration** ([docs/mdm-managed-config.md](docs/mdm-managed-config.md)):
  an MDM can push a TAK server (self-enrollment or a .p12), callsign, team and
  role, and start the beacon; those items are read-only on the device.
- No Google Play services dependency: it runs on de-Googled fleet devices.

```bash
cd tracker
./gradlew :app:testDebugUnitTest     # CoT, MGRS, enrollment parsing
./gradlew :app:assembleDebug         # com.taksolutions.takbeacon.debug
./gradlew :app:bundleRelease         # for Play; see docs/play-release.md
```

## Provenance

TAK Beacon is a clean-room implementation. It replicates the *feature set* of
OpenTAK Tracker, but no code, resources or protocol definitions were taken from
that app or its source. Everything here is written against public TAK
conventions: CoT event types, the TAK Server certificate-enrollment API, and the
data package format. Keep it that way; it matters for the tak.gov submission.

## Release order

1. App → Google Play ([docs/play-release.md](docs/play-release.md)).
2. Download the Play-signed universal APK (App bundle explorer, Signed universal
   APK), keep it in `~/atak-dist/takbeacon-app/`, then stage it into the plugin:
   `plugins/TAKBeacon/scripts/stage-app.sh <apk>` (it checks the app is signed by Play's app signing key, `1D:62:9D:…:1C:42`).
3. `plugins/TAKBeacon/scripts/submit.sh` builds one tak.gov zip per ATAK target
   in `~/atak-dist/`, running every atak-plugin-pipeline gate.

Day-to-day plugin builds: `plugins/TAKBeacon/scripts/build.sh <5.6.0|5.7.0|5.8.0|5.9.0|all> [debug]`.

## License

Apache License 2.0 ([LICENSE](LICENSE)). The plugin's files that came from the
ATAK SDK template are listed in [plugins/TAKBeacon/NOTICE.md](plugins/TAKBeacon/NOTICE.md).
