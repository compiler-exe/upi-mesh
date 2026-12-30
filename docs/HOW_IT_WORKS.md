# How it works

## The flow

```
 ONLINE, ONCE                      OFFLINE                                   ANY PHONE ONLINE
 ───────────────                   ───────                                   ────────────────
 register phone  ─┐   payer's phone: check PIN locally                       bridge uploads packet
 (public key)     │   spend from offline wallet, counter n                   server: decrypt → check
 load wallet ₹X ──┤   sign (Keystore) → encrypt for server ──BLE──▶ payee:   signature against the
 get certificate ─┘   └─ handoff ─────────────────────────────────▶ verify   registered device → fresh?
                       packet ──BLE──▶ stranger ──BLE──▶ stranger ──▶ …       → settle ONCE from escrow
```

1. **Register (online, once).** The phone generates a P-256 key pair inside the Android Keystore and sends
   only the public key. The server stores it and returns a bridge token plus its own two public keys
   (encryption + signing), which the phone caches.
2. **Load the offline wallet (online).** Money moves from the bank balance into an escrow held by the server
   for that device (max ₹2,000). The server signs a **wallet certificate**: *device D of user V holds up to
   ₹X, valid 7 days*.
3. **Pay (offline).** The phone checks the PIN locally (PBKDF2 hash), takes the amount from the local wallet,
   and builds a payment: `paymentId, sender, device, receiver, amount, counter, time`. It **signs** it with
   the Keystore key and **encrypts** it for the server (ECIES), producing a ~360-byte mesh packet.
4. **Hand off.** If the payee is nearby, the payer's phone sends them the signed payment + certificate. The
   payee's phone checks offline that the certificate is the server's, the signature is that device's, the
   payment is to them and within the wallet limit. Then it makes **its own** encrypted copy to deliver.
5. **Gossip.** Phones advertise over BLE, find each other, and push packets the other lacks. Each hop lowers
   the TTL. Packet ids are hashes of their contents, so relays can't fake them. Strangers can't read anything.
6. **Settle.** The first phone with internet uploads. The server decrypts, checks the signature against the
   registered device, checks age, then in **one database transaction** debits the device's escrow and credits
   the payee. Every other copy is answered `DUPLICATE`.

## Why it's safe (the questions judges ask)

| Attack | What stops it |
|---|---|
| A relay reads the amount | ECIES: ECDH P-256 + HKDF-SHA256 + AES-256-GCM. Only the server's private key opens it |
| A relay changes the amount | AES-GCM fails to decrypt if any bit changes; the inner ECDSA signature fails too |
| Someone invents a payment from Alice | It must be signed by a key the server has registered for Alice. The server's public key alone is useless for this |
| Replay a payment later or many times | `paymentId` and `counter` are each unique per sending device, both enforced by the database; payments older than 7 days refused |
| Another phone copies your payment ID | A payment is identified by sending device + `paymentId`, so the copy counts as a separate payment and yours still settles |
| Many bridges upload the same payment at once | Device row lock + uniqueness check inside one transaction; UNIQUE constraints as a backstop. Tested with 12 concurrent copies |
| Server crashes mid-payment | Nothing is written until the single transaction commits; another copy settles later. Tested |
| Spend money you don't have | Offline payments can only come from escrowed wallet money; the server never debits escrow below zero |
| Guess the PIN | 4–6 digits are hashed with PBKDF2 (salted, 60–120k rounds); 5 wrong tries lock it for 5 minutes, on the phone and on the server |
| Steal the phone's key | It lives in the Android Keystore's secure hardware and can't be exported |
| Fake bridge floods the server | Uploads need a registered device's bridge token; rate limited per bridge |

## The trade-off that remains: offline double-spend

Offline, nobody can see the sender's live balance. A **modified** app could sign two ₹1,500 payments to two
people from a ₹2,000 wallet. Both payees verify them offline (genuine signature, within the certificate limit),
but at settlement the second one is `REJECTED: insufficient_wallet_balance`. Real UPI Lite takes the same
approach: a capped wallet, so the worst case is bounded by the cap. Mitigations already in place: hardware-backed keys,
counters, short certificate validity. Possible next steps: payees accept only small amounts offline, and
devices that ever overspend are blocked.

## Why these technologies

- **P-256 (ECDSA / ECDH):** supported everywhere, including the Android Keystore's secure hardware. Packets are
  much smaller than with RSA-2048, which matters over Bluetooth.
- **Kotlin everywhere:** the payment format, crypto and gossip rules are written once in `shared/` and run
  identically on the phone, the server and the simulator.
- **Spring Boot + JDBC (not JPA):** settlement is a few explicit SQL statements with row locks and constraints,
  which makes the "exactly once" guarantee easy to read and check.
- **Server-Sent Events:** one-way live updates to the website with automatic reconnect, without WebSocket complexity.

## Going to production (what's demo-only today)

| Demo | Production |
|---|---|
| Opening balances for new users | Real bank / NPCI integration, KYC |
| Keys in `data/server-keys.properties` | HSM or cloud KMS; key rotation using `keyId` |
| H2 in memory | PostgreSQL (profile included), backups, replicas |
| `http` to a laptop | HTTPS only; remove `usesCleartextTraffic` |
| Bridge token in SharedPreferences | Encrypted storage; Play Integrity / key attestation at registration |
| Phone-side PIN check only for offline payments | Keystore key bound to user authentication (biometric/PIN) |
| Relays keep settled packets until they expire | Server-signed "settled" receipts gossiped back so relays drop them early |
