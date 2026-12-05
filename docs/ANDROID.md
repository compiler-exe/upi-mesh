# Android app

## What you need

- **Android Studio** Ladybug (2024.2) or newer.
- **2–3 real Android phones**, Android 8.0+ with Bluetooth LE. Emulators have no Bluetooth.
- A laptop running the server, on the **same Wi-Fi** as the phones (for registering and for "bridge" moments).

## Build and install

1. Android Studio → **Open** → choose the project's root folder (the one with `settings.gradle.kts`).
   Not the `android` subfolder: the app depends on `shared/`.
2. Let Gradle sync. Studio writes `local.properties` with your SDK path; that's what makes the
   `android` module appear (see `settings.gradle.kts`).
3. Turn on USB debugging on each phone, plug it in, choose the **android** run configuration, press ▶.

## Find your laptop's IP (the phones need it)

- Windows: `ipconfig` → "IPv4 Address" of your Wi-Fi adapter, e.g. `192.168.1.23`.
- Linux/Mac: `ip addr` / `ifconfig`.

Server URL in the app: `http://192.168.1.23:8080`. If the phone can't connect, allow Java through the
Windows firewall for private networks.

## First launch on each phone

1. Grant **Nearby devices** (Bluetooth) and notifications.
2. Fill in: server URL, your name, a UPI ID (e.g. `ravi@demo`), a PIN, a demo opening balance. Tap **Register**.
   The phone creates its signing key in the Android Keystore and registers the public half.
   You can also use a seeded user (e.g. `alice@demo`, PIN `1234`): the phone is added as a new device.
3. **Wallet** → load e.g. ₹1,000 (needs internet).

## Demo with three phones

| Phone | Role |
|---|---|
| A | payer: Wi-Fi **off** (airplane mode, then turn Bluetooth back on) |
| B | payee: Wi-Fi off too |
| C | bridge: starts with Wi-Fi off, later walks "outside" (Wi-Fi on) |

1. All three apps open; Home shows "Relaying · N phone(s) nearby".
2. On B: **Receive** (shows its UPI ID).
3. On A: **Pay** → under "Nearby phones" tap **Who is it?** on B → tap it → amount + PIN → **Pay and hand to their phone**.
   B shows the payment as *pending, verified offline*. A's offline wallet goes down.
4. Within ~15 s the packet is passed on to C ("Passed 1 packet(s)…" under Mesh).
5. Turn C's Wi-Fi on. Within ~15 s C uploads; the server log shows `SETTLED`. Open `/dev/` on the laptop to see the ledger.
6. Turn A's or B's Wi-Fi back on: their history flips to **settled**, and their copy is reported as a duplicate.

## What it looks like

`docs/demo/android-design-preview.png` is a pixel-faithful HTML mock-up of the Home, Pay and Receive
screens (same colours, spacing and text as the Compose code), made so you can see the design before building.

## How the app is organised

```
android/src/main/kotlin/com/upimesh/android/
├── UpiMeshApp.kt            creates the shared objects once (AppGraph)
├── crypto/KeystoreSigner.kt hardware-backed P-256 signing key (never leaves the secure chip)
├── data/
│   ├── AppStore.kt          local storage: profile, wallet, history, carried packets
│   ├── ApiClient.kt         HTTP calls to the server
│   └── WalletRepository.kt  pay / receive / relay / sync: the app's money logic
├── mesh/
│   ├── MeshNode.kt          advertise + scan + gossip loop + identify/handoff
│   ├── MeshGattServer.kt    receives frames (INBOX) and serves our profile (PROFILE)
│   ├── GattClient.kt        connects to a peer, one BLE operation at a time
│   └── MeshService.kt       foreground service; tries to sync every 15 s when there's a network
└── ui/                      MainActivity (permissions), AppViewModel, Screens, Components, Theme
```

The wallet, signing, encryption, verification, gossip rules and Bluetooth framing all live in `shared/`,
the same code the server and simulator use, which is why they're covered by the unit tests.

## Troubleshooting

| Symptom | Fix |
|---|---|
| No `android` module in Studio | Open the root folder; check `local.properties` has `sdk.dir=…` |
| "Can't reach the server" | Same Wi-Fi? Right IP? Firewall? Try `http://<ip>:8080/api/status` in the phone's browser |
| "Advertising failed (code 1/5)" | Some phones can't advertise. They can still send and pay; use another phone as relay |
| Nearby list stays empty | Bluetooth on, app open on both phones, permissions granted. Android 11 and older also need Location on |
| GATT error 133 | Common Android BLE glitch; the app retries every few seconds. Toggling Bluetooth helps |
| Packets don't move in the background | Keep the notification (foreground service) running; some brands (Xiaomi, Oppo) need "no battery restrictions" for the app |
