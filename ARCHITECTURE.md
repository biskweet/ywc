# YWC — how the app works (notes for future agents)

A small Android app that logs in to Arkose+ once, then generates the rotating gym-entry QR
code on-device. This file explains the structure and the non-obvious parts. For the wire
protocol itself (the QR formula, the DDP/Meteor calls and their quirks), read
[`README.md`](README.md) first — it is the source of truth for the backend, and this file
assumes you've read it.

## TL;DR

- **Language/UI:** Kotlin + Jetpack Compose, single activity, MVVM. `minSdk 26`.
- **Backend:** Meteor DDP over a WebSocket to `wss://plus.arkose.com/websocket`. No REST.
- **What the app actually does:** log in → obtain a long-lived per-user QR `token` + the
  `gestixiId` from the profile → every 10 s, hash `token` with the current time window and
  render a QR → re-sync periodically to rotate tokens before they expire.
- **The QR is generated fully offline** from `(gestixiId, token)`; the network is only used
  to get and rotate those two values and to correct the clock.

## Build & run

Nothing Android is installed on the host — everything runs in a Podman container defined by
[`container/Containerfile`](container/Containerfile) (JDK 17, Gradle 8.11.1, SDK 35).

```
./build.sh            # unit tests + release APK -> out/ywc.apk
./build.sh dev        # unit tests + quick unsigned-by-R8 APK -> out/ywc-dev.apk
./build.sh test       # unit tests only
./build.sh adb ...    # adb inside the container, project mounted at /work
./build.sh clean      # remove image + gradle cache volume
```

`android/debug.keystore` is generated on first build and reused so new builds install over
old ones. It is **not** committed (see `.gitignore`); don't share it.

Install & iterate: `./build.sh adb install -r out/ywc.apk`. Logs: `./build.sh adb logcat -s ArkoseRepository DdpClient`.

## Code map

All under `android/app/src/main/java/fr/ywc/app/`:

| File | Responsibility |
|------|----------------|
| `QrCode.kt` | Pure functions: `boundary(nowMs)`, `payload(gestixiId, token, nowMs)`, `zeroPayload(gestixiId)` (placeholder when there is no token), `sha256Hex`, and ZXing bitmap `render`. No Android state beyond `Bitmap`. This is the part covered by unit tests. |
| `DdpClient.kt` | One WebSocket = one `DdpClient`. Connect handshake, ping/pong, `call(method, vararg params)` returning the Meteor `result`. Also **captures the auto-published `users` collection** so the repo can read the logged-in user's profile (`awaitUserDoc`). |
| `ArkoseRepository.kt` | All backend logic + encrypted persistence. Login, resume-token rotation, QR token acquisition/rotation, clock sync. The only stateful/secret-holding class. `login`/`sync` return a one-line, user-facing description of what happened (server `status` values translated by `describeStatus`). |
| `MainViewModel.kt` | `UiState` + the foreground sync loop. Owns *when* syncs happen; delegates *what* to the repo. Puts the repo's outcome message in `UiState.info`. |
| `MainActivity.kt` | Compose UI: login screen and QR screen. The QR is hidden behind a "Show QR code" button and hidden again when the app is stopped; `QrPanel` (composed only while shown) owns the per-frame countdown tick and max-brightness/keep-screen-on. The QR screen shows the last sync outcome and time, a collapsible help text for the buttons, and confirmation dialogs for "New token" and "Log out". |

`android/app/src/test/.../QrCodeTest.kt` checks `boundary`/`payload` against reference
values computed independently (Python `hashlib`). Keep these green — they're the guard on
the formula.

## The QR formula (see README for full detail)

```
boundary = (floor(now_ms / 10000) + 1) * 10          # next 10s mark, in epoch seconds
qr       = "{gestixiId}-{sha256(SALT + token + boundary + SALT)}-arkose+"
SALT     = "paH3tGeqmugkUT5Ls"
```

The QR screen recomputes `boundary` every tick but only re-renders the (expensive) bitmap
when `boundary` or the credentials change — see the `remember(creds, boundary)` in
`MainActivity.QrScreen`.

## Backend protocol — the parts that bit us

The original `README.md` was wrong in ways that cost real debugging time. These are now
documented in `README.md` and implemented in `ArkoseRepository`:

1. **`_users.createQrCodeTokenIfNotExists` takes one object param**, not `[]`:
   `{groupSlug:"arkose", version:"2.11.3"}`. Every other shape returns `Match failed [400]`.
   The version is `QR_CLIENT_VERSION` in `ArkoseRepository` — bump it if the server adds a
   minimum-version check.
2. **The server stores only `sha256(token)`.** The raw token is returned exactly once, when
   a token is *generated*. If one already exists, `createQrCodeTokenIfNotExists` returns a
   bare `{status:"canChange"}` with **no token**. To hold a usable token you must mint a new
   one with `_users.refreshQrCodeTokenByUserRequest`.
3. **Minting a token invalidates the previous one.** So this app and the official phone app
   fight over the account: whichever mints last wins. **Use one generator per account.** The
   app does `refreshQrCodeTokenByUserRequest` only on first setup and on the explicit "New
   token" button; routine syncs use `refreshQrCodeTokenWithPreviousToken` which can return
   `unchanged` (keep what you have).
4. **`gestixiId` is not in the QR result.** It comes from the user profile
   (`profile.gestixiIds[0]`), which Meteor auto-publishes after login. `DdpClient` captures
   that; `ArkoseRepository.resolveGestixiId` reads it and calls `_users.tryGestixiImport` if
   the array is empty.
5. **Clock method is `_layout.getServerDateNow`**, not `getServerDateNow`. It's optional —
   failure falls back to the device clock. The offset is stored and applied to the QR time.

## Token lifecycles (two independent tokens — don't confuse them)

- **Meteor resume token** — proves the DDP session. Stored encrypted; renewed via
  `getNewToken` ~30 days before its ~90-day expiry. If rejected, the app silently
  re-logs-in using the stored password **digest** (so login is "once"); if that also fails
  it surfaces `ReauthRequiredException` and shows the login screen (email prefilled).
- **QR token** — the per-user secret hashed into the code. 180-day validity; rotated ~7
  days before expiry. This is the one that clashes with the official app.

## Persistence & security

- Everything sensitive lives in `EncryptedSharedPreferences` (`arkose_secure`), including
  the **SHA-256 digest of the password**. The digest is kept so re-login is automatic — to
  Meteor it is password-equivalent. If a reviewer objects, the alternative is dropping
  `K_DIGEST` and forcing a manual re-login whenever the resume token can't be renewed.
- If the keystore key is lost (device restore), `openPrefs` wipes and recreates the store
  rather than crashing — the user just logs in again.
- `allowBackup=false`; no analytics; no data leaves the device except to `plus.arkose.com`.

## Sync timing (who calls the backend, when)

`MainViewModel.onForeground()` starts a loop while the app is foregrounded: sync if the last
sync is older than 30 min (or there are no credentials yet), then every 30 min, retrying
after 1 min on failure. The QR keeps generating from cached credentials regardless of
network. Backgrounding cancels the loop. Login and the "Sync"/"New token" buttons sync on
demand.

## What the QR screen shows

- **A token is held:** the rotating code, a 10 s countdown, and below the buttons the outcome
  of the last sync (`UiState.info`, e.g. "token still valid until …", "server did not issue a
  new token (tooSoon)…") plus the last sync time. A forced refresh that returns no token is
  reported there; before, it was silently ignored.
- **No token** (first fetch failed, no `gestixiIds`, …): a **zeroed placeholder** QR,
  `{gestixiId or "null"}-<64 zeros>-arkose+`, mirroring the official app's zeroed code, with
  a note that it won't open the turnstile. The exact payload of the official placeholder is
  unverified; adjust `QrCode.zeroPayload` if a scan shows otherwise.
- The app never switches a held token to the placeholder by itself: the server's answers
  don't reveal whether another app has invalidated our token.

## Gotchas for the next change

- **Don't add a `url` or REST assumption** — it's all DDP method calls over one socket.
- **`DdpClient` is single-use.** Each `login`/`sync` opens a fresh socket in a `use {}`
  block. Don't try to keep one alive across syncs without reworking reconnection.
- **The `version` string is impersonating the official app on purpose.** It's the one lever
  the server might use to lock out old clients.
- **Multi-gym accounts:** `profile.gestixiIds` can hold several ids; the app uses the first.
  If a user can't get in at a specific gym, this is the first place to look.
- **`official/`** (gitignored) may hold the pulled official APK used to reverse the protocol.
  The bytecode is Hermes; it was disassembled with `hbc-decompiler` (pip `hermes-dec`). Re-pull
  with `./build.sh adb` if you need to re-check the protocol against a newer app version.
- **Verify before claiming it works end-to-end:** nothing here has been confirmed against a
  real turnstile in this repo's history. Unit tests cover only the formula.
