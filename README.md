# UPI Mesh: offline payments over a Bluetooth mesh

Pay someone with **no internet**. Your phone signs the payment with a key locked in its secure
hardware, encrypts it so only the bank can read it, and hands it to phones nearby over Bluetooth.
They pass it along, phone to phone, until **any** phone gets internet and uploads it. The server
checks it is genuine and settles it **exactly once**, however many copies arrive.

Honest name for the idea: **mesh-routed deferred settlement**. Money moves when the payment
reaches the server, not at the moment you tap Pay. The offline wallet (below) is what makes
accepting such a payment reasonably safe.

```
 [Alice's phone] --BLE--> [stranger] --BLE--> [stranger] --BLE--> [Dave's phone] --4G--> [server]
  signs + encrypts         can't read it        can't read it       walks outside        verifies, settles once
```

## What's in this project

| Folder | What it is | Language |
|---|---|---|
| `shared/` | The core rules used by **both** phone and server: payment format, ECDSA signing, ECIES encryption, offline wallet, wallet certificates, gossip rules, Bluetooth message framing | Kotlin (plain JVM) |
| `server/` | Spring Boot backend: users, devices, offline wallets, bridge uploads, atomic settlement, ledger, live events, Swagger docs, and a **mesh simulator** for the website demo | Kotlin + Spring Boot 3 |
| `android/` | The phone app: Jetpack Compose UI, Android Keystore key, Bluetooth LE mesh (advertise, scan, GATT), offline pay/receive, bridge uploads in a foreground service | Kotlin + Compose |
| `docs/` | `FRONTEND_GUIDE.md` (for building the website), `ANDROID.md`, `HOW_IT_WORKS.md` (design and security, good for a pitch) | |

The server also ships a polished **demo website** at `/dev/` (animated basement map, UPI-style pay screen,
payment journey tracker, live activity). Build your own site on the same API, or extend this one.
Screenshots are in `docs/demo/`.

## Run the server (5 minutes)

Needs **JDK 17 or newer** (`java -version`). Nothing else: Gradle downloads itself.

```bash
# Windows
gradlew.bat :server:bootRun
# Mac / Linux
./gradlew :server:bootRun
```

The first run downloads Gradle and the libraries (a few minutes). Then open:

| URL | What |
|---|---|
| http://localhost:8080/dev/ | Demo website: animated map of phones, pay, payment journey, live activity, ledger |
| http://localhost:8080/swagger-ui | Every API endpoint, with "Try it out" |
| http://localhost:8080/api/events | Live event stream (Server-Sent Events) |

On start the server creates demo data (in memory, fresh on every restart): six people
`alice bob carol dave eve frank @demo`, **PIN 1234** for all, and six simulated phones in a line
across a basement. Only Dave's phone, by the exit, has internet.

### Try the demo
1. Pay **Alice → Bob ₹500**. Bob is next to Alice, so his phone verifies it offline (see the receipt).
2. Press **Pass packets** four times and watch packets fly across the map, one hop per press.
3. Press **Upload to bank**. Dave's phone uploads two copies (Alice's and Bob's): one settles, the other is
   blocked as a duplicate. The **Payment journey** card ticks through every stage.
4. In Transactions → Phones, switch Carol's internet on and upload again: every copy is a duplicate. Nobody is paid twice.
5. Drag phones around the map to break or join the chain. Turn on **Auto-run** to let it play by itself.

## Run the tests

```bash
./gradlew test
```

| Test | Proves |
|---|---|
| `SharedCryptoTest` | encryption round-trips and detects any flipped byte; signatures break if the amount changes; wallet refuses overspending; receiver catches fake certificates/devices; gossip rules |
| `MeshWireTest` | Bluetooth messages survive splitting into frames at every MTU, out of order and duplicated |
| `LedgerSecurityTest` | forged payment refused; your device can't spend someone else's money; tampered packets refused; **12 copies uploaded at the same instant settle exactly once**; reused counter refused; overspending the escrow rejected; stale packets refused; a database failure mid-payment loses nothing; PIN lockout; wallet limit; keys survive restart; simulator carries a payment across the basement |
| `ApiIntegrationTest` | the same flow over real HTTP with the real database, including 5 simultaneous uploads |

## Build the Android app

Open this **whole folder** in Android Studio (Ladybug or newer). It finds the `android` module,
downloads the SDK pieces, and you press Run. You need **2–3 real phones** (emulators have no
Bluetooth). Full steps: [`docs/ANDROID.md`](docs/ANDROID.md).

## Build your website

Everything your site needs (every endpoint, JSON shapes, live events, CORS, a suggested page
layout) is in [`docs/FRONTEND_GUIDE.md`](docs/FRONTEND_GUIDE.md). CORS already allows
`localhost:5173` (Vite) and `localhost:3000`.

## Use PostgreSQL instead of the in-memory database

```bash
createdb upimesh
./gradlew :server:bootRun --args='--spring.profiles.active=postgres'
```
Set `DB_USER` / `DB_PASSWORD` if they're not `postgres`/`postgres`. Demo seeding is off in this mode.

## Configuration (`server/src/main/resources/application.yml`)

| Setting | Default | Meaning |
|---|---|---|
| `upi.max-wallet-paise` | 200000 | Offline wallet cap (₹2,000) |
| `upi.certificate-validity-hours` | 168 | How long a wallet certificate is valid offline |
| `upi.max-packet-age-hours` | 168 | Older payments are refused |
| `upi.cors-origins` | 5173, 3000 | Where your website runs during development |
| `upi.simulator-enabled` / `upi.seed-demo-data` | true | Turn the demo off for real use |
| `upi.keys-file` | `data/server-keys.properties` | Server keys (created on first run, **never commit it**) |

## Honest limitations

- **It's deferred, not instant.** The payee holds a verified promise until some phone reaches the server.
- **Double-spending is limited, not impossible.** An honest app can't spend more than its offline wallet,
  and the server never pays out more than the wallet's escrow. But a *modified* app could show the same
  ₹500 to two people offline; the second one is rejected at settlement. The certificate caps the risk at the
  wallet size (₹2,000), the same trade-off UPI Lite makes.
- **Bluetooth in the background is limited.** Android throttles background BLE. Relaying works while the app
  is open or its foreground service (with notification) is running. iPhones are not supported.
- **Demo shortcuts:** opening balances for new users, plain `http` to a laptop, the bridge token in normal app
  storage. See `docs/HOW_IT_WORKS.md` → "Going to production".

## How this was verified

The `shared` module and the server's core logic were compiled and tested (24 unit tests), and the full
flow was run end to end through the same HTTP API and the `/dev/` console. The Spring Boot wiring
(`server/.../web`, `store`, `config`) and the Android app could not be compiled where this was built
(no access to Maven Central or the Android SDK), so build them once on your machine: `./gradlew test`
for the server, Android Studio for the app. If anything fails to compile, the error message will point
at the line.
