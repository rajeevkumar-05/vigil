# Vigil

**When the mobile network is gone, Vigil turns a trapped person's phone into a Bluetooth beacon that rescuers can find, triage and make ring loudly — and it still helps find people who don't have the app.**

An Offline Android app (Kotlin + Jetpack Compose). No internet, no SIM, no servers: works in **Airplane Mode with Bluetooth on**.

> Prototype built for a hackathon. Not a replacement for emergency services.

---

## What it does

### If you need help — *Help me* tab
- **Send SOS** (or start with a 30-second *"Are you okay?"* check that sends SOS only if you don't answer).
- Broadcasts a tiny Bluetooth Low Energy beacon: your ID, battery, minutes without moving, SOS status, **condition** (injured / trapped / hard to breathe / people with you) and **fall detection**.
- When a verified rescuer calls, the phone **rings at full volume (even on silent), flashes the torch and vibrates**.
- *"You have been found"* when rescuers mark you as found — the beacon then turns off to save battery.

### If you are searching — *Find* and *Listen* tabs
- **With the app:** everyone who sent SOS, **most urgent first** (Critical / High / Stable), with a distance estimate.
- **Make it ring:** 3 s alarm, 5 s silence — rescuers listen for voices or tapping in the gaps.
- **Mark as found** (two-tap confirm).
- **Security test:** a forged command and a 10-minute-old command are both refused by the survivor's phone.
- **Any device:** finds phones, watches and earbuds **without the app**, closest first; *Hide my team's devices* removes the rescuers' own gear.
- **Find direction:** spin with the phone against your chest — the body blocks the signal from behind, so a compass arrow points the way.
- **Listen:** the phone asks *"knock three times"* and counts knocks — works even if the person has no phone.

---

## How it works

```
 Survivor phone                                   Rescuer phone
 ──────────────                                   ─────────────
 Foreground service                               BLE scanner (filtered by our UUID)
   BLE advertiser  ── beacon, 1–4× per second ──▶   Kalman-filtered RSSI → distance
   (5-byte telemetry)                               Urgency score → sorted list
   GATT server     ◀── signed command (GATT) ───   GATT client: connect → MTU → write → close
     verify ECDSA + timestamp + replay
     → alarm: 3.5 kHz tone, torch, vibration
```

### Beacon packet (legacy advertisement, 30 of 31 bytes)
| Part | Bytes |
|---|---|
| Flags | 3 |
| 128-bit service UUID `5a7e0001-3c1d-4b8e-9f2a-0e5c1d0a5051` | 18 |
| Manufacturer data: company ID `0xFFFF` (test ID) + 5-byte payload | 9 |

**5-byte payload**
| Byte | Bits | Meaning |
|---|---|---|
| 0–1 | all | Session ID (persistent, survives Bluetooth address randomisation) |
| 2 | 0–6 | Battery % · bit 7 = fall / impact detected |
| 3 | 0–6 | Minutes without moving (0–127) · bit 7 = posture bit 0 |
| 4 | 0–1 | Status: 0 moving, 1 still, 2 SOS |
| 4 | 2 / 3 / 4 | Injured / trapped / hard to breathe |
| 4 | 5–6 | People with me (0–3+) |
| 4 | 7 | Posture bit 1 (unknown / upright / flat / on side) |

### Signed commands (GATT write, ~80 bytes)
`[command 1 B][timestamp ms 8 B][ECDSA P-256 signature over the first 9 bytes]`

Commands: `0x00` stop · `0x01` hail (3 s on / 5 s off) · `0x02` continuous · `0x03` found.
The survivor rejects: bad signature, timestamp outside ±5 min, and any timestamp not newer than the last accepted one (replay protection, persisted).
The rescuer negotiates a larger MTU; the survivor also accepts Android "long writes".

### Battery
- Beacon: 4×/s during SOS, 1×/s otherwise, and 1×/s with fewer sensors below 30 % battery or under Android Battery Saver.
- Motion sensors are batched so the phone can sleep.
- Rescuer scanning defaults to a power-saving mode and pauses when the app leaves the screen.
- Wake lock is held only while the alarm rings (15-minute cap). The app never asks to bypass battery optimisation.

### Android 14 / 15 compliance
`foregroundServiceType="connectedDevice"`, runtime `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, `POST_NOTIFICATIONS`; the foreground service is started only from a visible screen. GATT error 133 is avoided with `TRANSPORT_LE`, one connection at a time, strictly sequential operations and one automatic retry.

---

## Build and run

Requirements: Android Studio (Ladybug or newer), **two Android phones** (Android 8+, BLE).

1. Open this folder in Android Studio and let Gradle sync (Gradle 9.1, Android Gradle Plugin 8.13, Kotlin 2.2).
2. Enable **USB debugging** on each phone, connect it, and press **Run**.
3. Or install the prebuilt **`Vigil-demo.apk`** (see Releases) directly on each phone.

### Try it with one phone
Menu (top right) → **Demo mode**. *Find* shows three simulated people marked "Demo". *Make it ring* rings your own phone; the security test runs the real signature checks; *Mark as found* works. *Any device* and *Listen* use the real radio and microphone.

### Try it with two phones
1. Both phones: **Airplane Mode on, Bluetooth on**.
2. Phone A → **Help me → Send SOS now** → tap *Injured*.
3. Phone B → **Find → With the app → Start searching** → the person appears as *Critical*.
4. Tap the person → **Make it ring** → Phone A rings, flashes and vibrates.
5. **Security test → Fake rescuer** → *Rejected — invalid signature*.
6. **Find → Any device** → nearby phones and earbuds without the app.

---

## Project layout
```
app/src/main/java/com/rescue/beacon/
  ble/        BleProtocol (packet), ProbeProtocol (signed commands), permissions
  survivor/   SurvivorBeaconService (advertiser + GATT server), ProbeAlarm, TelemetrySource
  rescuer/    RescuerViewModel (scanner), ProbeClient (GATT client), Kalman/distance,
              UrgencyScorer, DeviceClassifier, DirectionFinder, KnockViewModel
  ui/         Compose screens: Home, Help me, Find, Listen, help guide, theme
removed_features/   Prototyped but cut to keep the app focused (team sharing, search map)
```

## Limitations
- Bluetooth range through concrete is a few metres — a **last-metres** tool, used after other methods narrow the area.
- Android first: iOS restricts background Bluetooth advertising, and sounding an alarm through silent mode needs Apple's *Critical Alerts* entitlement.
- Bluetooth must be on; the survivor needs the app for the full experience (*Any device* and *Listen* cover people without it).
- Distance, direction and fall detection are estimates.
- **Prototype security:** the rescuer signing key is inside the app; a real deployment keeps it only on rescue-team devices.
- In an Urban environment where there are debris and thick concrete walls the signal can become very weak, so one need to navigate very close to the source to detect the device.

## What's next
Multi-hop BLE mesh relaying between survivors' phones · barometer-based "≈ 3 m below you" · rescue-team coordination map (prototyped in `removed_features/`) · iOS app.

## Credits
- Built with **Kotlin**, **Jetpack Compose**, **Material 3**, **AndroidX** (Activity, Lifecycle, Core) and **Kotlin coroutines** — all Apache 2.0.
- Development assisted by **Claude (Anthropic)** as an AI pair programmer.
- No other third-party libraries.
