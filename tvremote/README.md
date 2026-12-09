# TV Remote: phone remote for Android TV / Google TV

Replaces the physical remotes for the Hako Mini (Android TV box) and the Yaber projector.
Both speak the Android TV Remote v2 protocol, so one implementation covers both.
Everything stays on the home network. There are no accounts, no analytics and no internet calls.

## Status

| Step | State |
|---|---|
| Task Zero: discovery check | Hako Mini advertises `_androidtvremote2._tcp` at 192.168.1.127. **Projector not checked yet.** |
| 1. Discovery | Built (jmDNS). Needs a run on the real network. |
| 2. Pairing | Built. The hash is checked against the reference implementation. Needs a real device. |
| 3. Persistent key and reconnect | Built (Keystore key, pinned device key, device file). Needs a real device. |
| 4. Send a key | Built and tested against a simulated TV. **Gate: confirm the Hako Mini responds.** |
| 5–9 | Basic versions are in the test build: D-pad, core keys, device tabs, text, reconnect. Not finished. |

## Protocol source

Ported from [`androidtvremote2`](https://github.com/tronikos/androidtvremote2) v0.3.3, the
Python library behind Home Assistant's Android TV Remote integration:

- `.proto` files copied unchanged, apart from the Java package option
- Pairing flow and hash from `pairing.py`
- Session handling from `remote.py`: configure, set_active, ping, IME, volume and the 16 s idle cut-off

`tools/make_test_vectors.py` runs the reference library's own certificate generator and hash.
`ProtocolTest` checks that the Kotlin port produces the same bytes.

**Pairing hash:**
`SHA-256(client modulus, client exponent, server modulus, server exponent, last 4 code digits as 2 bytes)`.
Every number is minimal unsigned big-endian. The first two digits of the code are a checksum, equal to `hash[0]`.

## Decisions

- **Key events are sent once, as `SHORT`.** The reference sends one `SHORT` event, not separate down and up events.
  `START_LONG` and `END_LONG` exist for press-and-hold.
- **The client key lives in the Android Keystore** (RSA-2048, PKCS#1 and PSS) and has a self-signed certificate.
  The certificate has no SAN or basic-constraints extensions, unlike the reference's.
  If a device rejects it, the fallback is an encrypted PKCS#12 file. That fallback isn't built until we see a rejection.
- **The pin is the SHA-256 of the device's public key, not of the whole certificate.**
  A device that reissues its certificate with the same key stays trusted. A new key is always refused.
- **Port 6466 vs 6467:** I expect both ports to present the same certificate.
  If a device shows a different key on 6466 within 60 s of pairing, the app adopts it once and writes a `NOTE` line to the log.
  At any other time a changed key blocks the connection, and the app asks whether to re-pair.
- **Device records are a JSON file written with AtomicFile, not DataStore or Room.**
  It is read synchronously at startup and written atomically. The data is too small to need a database.
- **The Keystore key is never deleted or rotated by the app.** There is no "reset identity" option yet.
- **Sessions stay open for 30 s in the background**, then close. They reopen when the app returns to the foreground.

## Roadmap (not v1)

Home-screen widget and quick-settings tile, Wear OS, macros, voice, IR, other devices.

## Build

```sh
cd tvremote
./gradlew :protocol:test assembleDebug     # needs the Android SDK
gradle -PprotocolOnly :protocol:test         # protocol only, no SDK needed
```

GitHub Actions (the "TV Remote" workflow) builds the debug APK on every push and uploads it as the `tvremote-debug-apk` artifact.
