# Frontend guide: building the website

Everything here is real output from the running server. Base URL during development:
`http://localhost:8080`. Interactive docs with "Try it out": `http://localhost:8080/swagger-ui`.

## Ground rules

- **JSON in, JSON out.** Send `Content-Type: application/json`.
- **Money:** every amount comes twice: `amountPaise` (exact integer, use it for maths and requests)
  and `amount` (display string like `"₹500.00"`). Requests always take **paise** (₹1 = 100 paise).
- **Times:** epoch milliseconds (`new Date(ms)`).
- **Errors:** always `{"error": "<code>", "message": "<show this to users>"}` with a 4xx/5xx status.
  Switch on `error`, show `message`.
- **CORS:** `http://localhost:5173`, `http://localhost:3000` and `http://127.0.0.1:5173` are allowed.
  Using another port? Add it under `upi.cors-origins` in `server/src/main/resources/application.yml`.

```js
const API = "http://localhost:8080";
async function api(path, { method = "GET", body } = {}) {
  const res = await fetch(API + path, {
    method,
    headers: { "Content-Type": "application/json" },
    body: body ? JSON.stringify(body) : undefined,
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw data;              // { error, message }
  return data;
}
const rupeesToPaise = (r) => Math.round(Number(r) * 100);
```

## Suggested pages

1. **Live mesh map**: the main demo screen. `GET /api/sim/mesh` gives phones with `x, y` in a 100×100
   space, `range` (Bluetooth radius) and `links` (pairs in range). Draw phones, range circles, links, and
   a badge with `packetCount`. Animate `PACKET_HOP` events along links. Let users drag phones
   (`PATCH /api/sim/phones/{id}`) and toggle internet.
2. **Pay panel**: pick phone + receiver + amount + PIN → `POST /api/sim/payments`.
3. **Controls**: Gossip, Upload, Step, Auto, Reset.
4. **Ledger / balances**: `GET /api/transactions`, `GET /api/users`.
5. **Event feed**: `EventSource("/api/events")`.
6. **Security showcase** (optional, great for judges): show `handoffVerified`, `DUPLICATE` outcomes,
   and the "Why it's safe" points from `HOW_IT_WORKS.md`.

The `/dev/` demo site (`server/src/main/resources/static/dev/index.html`) implements all of the above in one file of plain HTML/CSS/JS with no libraries: copy from it freely.

## Live events (Server-Sent Events)

```js
const es = new EventSource(API + "/api/events");
es.onmessage = (m) => {
  const e = JSON.parse(m.data);   // { id, type, atMillis, message, data }
  // e.g. if (e.type === "PACKET_HOP") animate(e.data.from, e.data.to);
  refreshSoon();                  // debounce a re-fetch of /api/sim/mesh etc.
};
```

Real event:
```json
{"id":86,"type":"PACKET_HOP","atMillis":1796184490587,
 "message":"phone-eve → phone-frank: packet 343c8c21 (TTL 6)",
 "data":{"from":"phone-eve","to":"phone-frank","packetId":"343c8c21ac8d921ccc502ebfd4bee282","ttl":6}}
```

| `type` | `data` fields | When |
|---|---|---|
| `PAYMENT_CREATED` | phoneId, paymentId, packetId, amountPaise, receiverVpa | A phone signed a payment offline |
| `DIRECT_HANDOFF` | from, to, paymentId, verified, reason | Payer's phone handed it to the payee's phone, which checked it offline |
| `PACKET_HOP` | from, to, packetId, ttl | A packet moved one hop |
| `BRIDGE_UPLOAD` | bridgeDeviceId, packetId, ttl | A phone with internet uploaded a packet |
| `SETTLED` | paymentId, senderVpa, receiverVpa, amountPaise, bridgeDeviceId, packetId, hopCount | Money moved |
| `DUPLICATE` | paymentId, bridgeDeviceId, packetId | Another copy of an already-settled payment, ignored |
| `REJECTED` | paymentId, reason, packetId | Recorded as failed (e.g. `insufficient_wallet_balance`) |
| `INVALID` | packetId, paymentId, reason, bridgeDeviceId | Not a genuine payment (forged, tampered, expired) |
| `WALLET_LOADED` / `WALLET_UNLOADED` | vpa, deviceId, amountPaise, walletBalancePaise | |
| `USER_REGISTERED`, `DEVICE_REGISTERED`, `PHONE_UPDATED`, `MESH_RESET` | various | |

No SSE in your stack? Poll `GET /api/events/recent?after=<lastId>` instead.

## Simulator endpoints (what the website mostly uses)

### `GET /api/sim/mesh`
```json
{"width":100,"height":100,"range":25.0,"round":6,"autoEnabled":false,"autoIntervalMs":1500,
 "phones":[{"id":"phone-bob","label":"Bob's phone","ownerVpa":"bob@demo","deviceId":"dev-38cece98-2e36",
   "x":18.0,"y":60.0,"hasInternet":false,"walletBalancePaise":85000,"walletBalance":"₹850.00",
   "packetCount":5,"packets":[{"packetId":"f8505408afa955649fbe1841410874f6","ttl":8,"ageSeconds":539}],
   "payments":[{"paymentId":"6f832269-…","direction":"SENT","counterpartyVpa":"alice@demo","amountPaise":15000,
     "amount":"₹150.00","status":"PENDING","verifiedOffline":false,"createdAt":1796184489453}],
   "neighbours":["phone-alice","phone-eve"]}],
 "links":[{"a":"phone-alice","b":"phone-bob"},{"a":"phone-alice","b":"phone-eve"}]}
```

### `POST /api/sim/payments`
Request `{"fromPhone":"phone-bob","toVpa":"alice@demo","amountPaise":15000,"pin":"1234"}`
```json
{"paymentId":"6f832269-472c-4c32-bbc9-e97b356d7921","fromPhone":"phone-bob","senderVpa":"bob@demo",
 "receiverVpa":"alice@demo","amountPaise":15000,"amount":"₹150.00","counter":1,
 "packetId":"f68b139f40873c4b12ffb9e011d11a42","packetBytes":358,
 "handedOffTo":"phone-alice","handoffVerified":true,"handoffReason":null,"walletBalancePaise":85000}
```
`handedOffTo` is null when the payee's phone isn't in range (then it only travels by mesh).
Errors: `wrong_pin` (401), `wallet_error` (409, e.g. not enough in the offline wallet), `phone_not_found` (404).

### Other simulator calls
| Call | Body | Returns |
|---|---|---|
| `POST /api/sim/gossip` | – | `{"round":6,"transfers":[{"from","to","packetId","ttl"}]}` |
| `POST /api/sim/flush` | – | `{"uploads":[{"phoneId","packetId","outcome","paymentId","reason"}]}` |
| `POST /api/sim/step` | – | `{"gossip":{…},"flush":{…}}` |
| `POST /api/sim/auto` | `{"enabled":true,"intervalMs":1500}` | mesh |
| `POST /api/sim/reset` | – | mesh (packets cleared, phones moved back; balances kept) |
| `PATCH /api/sim/phones/{id}` | `{"x":40,"y":50}` and/or `{"hasInternet":true}` | phone |
| `POST /api/sim/phones` | `{"id":"phone-zara","label":"Zara's phone","ownerVpa":"zara@demo","pin":"1234","x":50,"y":20,"hasInternet":false,"walletPaise":50000}` | phone (user must exist) |

## Accounts, wallet, ledger

| Call | Body / params | Returns |
|---|---|---|
| `GET /api/status` | | `{"status":"ok","keyId","users","simulatorEnabled","serverTime"}` |
| `GET /api/users` | | `[{"vpa":"alice@demo","name":"Alice","balancePaise":300000,"balance":"₹3,000.00","createdAt":…}]` |
| `GET /api/users/{vpa}` | | `{"user":{…},"devices":[{"deviceId","vpa","label","walletBalancePaise","walletBalance","publicKeyFingerprint","createdAt"}]}` |
| `POST /api/users` | `{"vpa":"zara@demo","name":"Zara","pin":"1234","openingBalancePaise":100000}` | user (201). Errors: `user_exists`, `invalid_vpa`, `invalid_pin` |
| `GET /api/transactions?vpa=&limit=` | | newest first, see below |
| `GET /api/transactions/{paymentId}?senderDeviceId=` | `senderDeviceId` is required | one settlement, 404 `not_settled_yet`, or 400 `sender_device_required` |
| `POST /api/wallet/load` / `unload` | `{"deviceId","pin","amountPaise"}` | `{"user","device","certificate"}` |
| `GET /api/server-keys` | | public keys (phones cache these) |

Settlement:
```json
{"paymentId":"3f10ffab-3e4b-40c2-8b13-d40a28c7ed82","senderVpa":"alice@demo","senderDeviceId":"dev-fa755a3c-c0a5",
 "receiverVpa":"bob@demo","amountPaise":25000,"amount":"₹250.00","counter":3,"status":"SETTLED","reason":null,
 "signedAt":1796183949660,"settledAt":1796183957502,"delaySeconds":7,
 "bridgeDeviceId":"dev-d4c6a2c7-566c","hopCount":4,"packetId":"d30fff3b133b788c78a6b7d483fee62e"}
```
Show `delaySeconds` ("paid offline, reached the bank 7 s later via 4 hops"): it tells the story well.
Map `bridgeDeviceId` to a phone with `mesh.phones.find(p => p.deviceId === id)`.

## Endpoints the website should NOT call

`POST /api/devices`, `POST /api/bridge/ingest`, `/ingest-batch` and `/api/wallet/certificate` are for
phones (they need a device key or a bridge token). The simulator calls the same code internally.
