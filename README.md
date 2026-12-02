# Arkose+ gym QR code

The Arkose+ app shows a QR code at the gym turnstile. The code is **generated on your
device** and **rotates every 10 seconds** — it is not a fixed value. Once you know two
per-account values, you can generate it yourself without the app.

## How the code is built

```
qr = "{gestixiId}-{sha256(SALT + token + boundary + SALT)}-arkose+"
```

- `sha256(...)` is a SHA-256 hash, written as lowercase hex.
- The pieces are joined into one string; that string is what the QR encodes.

## The fields

| Field        | What it is                                                                 | Secret? |
|--------------|-----------------------------------------------------------------------------|---------|
| `gestixiId`  | Your gym-access id (Gestixi is the turnstile system). Appears as-is in the code. | Public  |
| `token`      | A per-user secret the Arkose backend issues to your account. Only hashed, never shown. | **Secret** |
| `SALT`       | A fixed string shared by all users: `paH3tGeqmugkUT5Ls`                      | Fixed   |
| `boundary`   | The time component that makes the code rotate (see below).                   | Derived |

### `boundary` (the rotating part)

```
boundary = (floor(now_ms / 10000) + 1) * 10
```

- `now_ms` is the current time in milliseconds (epoch).
- This rounds up to the **next 10-second mark**, expressed in **epoch seconds** (an
  integer that is always a multiple of 10).
- Because it changes every 10 seconds, the hash — and therefore the QR code — changes
  every 10 seconds too. The reader accepts the code for the current 10-second window.
- Your device clock needs to be roughly accurate (normal NTP sync is enough).

## How to get each field

- **`SALT`** — already known, fixed for everyone: `paH3tGeqmugkUT5Ls`.
- **`boundary`** — computed from the current time; nothing to fetch.
- **`gestixiId`** — read from your own user profile (`profile.gestixiIds[0]`), which the
  server publishes after login. It is **not** returned by the QR token method.
- **`token`** — minted by the Arkose backend. The server keeps only its hash, so the raw
  value is handed back exactly once, when it is (re)generated — see the backend flow below
  (or, if you have the phone, read the app's cached copy under the storage key
  `persistedQrToken_<yourUserId>`).

Once you have `gestixiId` and `token`, generation is fully offline — regenerate the
string every ~10 seconds and render it as a QR code.

## Fetching `gestixiId` and `token` from the backend

The Arkose backend is a **Meteor** server. You talk to it over a WebSocket using the DDP
protocol: open the socket, do the connect handshake, authenticate, then call the QR
method. Every message below is one JSON text frame.

**Endpoint:** `wss://plus.arkose.com/websocket`

There are two ways to authenticate. **Path A** (direct password) is trivial to script and
is all you need. **Path B** (SSO) is what the app itself actually does, documented in full
so you can reproduce or recognise it.

### 1. Connect handshake (both paths)

Send:

```json
{"msg":"connect","version":"1","support":["1"]}
```

Expect back a message with `"msg":"connected"` (it includes a `session` id you can ignore).

### 2. Authenticate

#### Path A — direct email + password (simplest)

Meteor never sends the raw password: it sends the **SHA-256 hash** of it (lowercase hex).
Normalize the email first (`email.trim().toLowerCase()`), compute `digest = sha256(password)`,
then send:

```json
{"msg":"method","method":"login","id":"1",
 "params":[{"user":{"email":"YOUR_EMAIL"},
            "password":{"digest":"SHA256_HEX_OF_PASSWORD","algorithm":"sha-256"}}]}
```

Notes on the selector the app builds:
- The email is **trimmed and lowercased** before hashing/sending — match that exactly.
- If your identifier has no `@`, the app sends it as `{"username":"..."}` instead of
  `{"email":"..."}`.

Expect back:

```json
{"msg":"result","id":"1",
 "result":{"id":"YOUR_USER_ID","token":"RESUME_TOKEN","tokenExpires":{"$date":...}}}
```

> ⚠️ The `token` returned **here** is the Meteor *login/resume* token — it is **not** the
> QR token. It only proves you are logged in for the rest of this connection. (You can
> reuse it on later connections by logging in with `{"resume":"RESUME_TOKEN"}` as the
> params instead of email/password.)

#### Path B — SSO / OAuth 2.0 + PKCE (what the app does)

The app's primary "Sign in" button does **not** send your password to `plus.arkose.com`.
It runs an OAuth 2.0 Authorization-Code + PKCE flow against a separate identity server,
`accounts.arkose.com`, and then trades the resulting code for a Meteor session. End to end:

**B.1 — Build the authorization request** (via `expo-auth-session`). Open a browser to:

```
https://accounts.arkose.com/authorize
    ?response_type=code
    &client_id=1XrXd5s3QWGrJHz1
    &scope=email
    &redirect_uri=arkoseplus://<redirect>      # app scheme is "arkoseplus"
    &code_challenge=<BASE64URL(SHA256(code_verifier))>
    &code_challenge_method=S256                # PKCE; code_verifier is kept in the app
    &state=<STATE>
    &display=redirect
```

`<STATE>` is not random bytes — it is base64 of a small JSON blob the Meteor OAuth client
builds:

```json
{"loginStyle":"redirect","credentialToken":"<random>","isCordova":false,"redirectUrl":"arkoseplus://<redirect>"}
```

**B.2 — User authenticates** on the `accounts.arkose.com` page (this is where the email +
password are actually entered). On success it redirects back to
`arkoseplus://<redirect>?code=<CODE>&state=<STATE>`.

**B.3 — Trade the code for a Meteor session.** The app does *not* hit an OAuth token
endpoint itself — it hands the code to the Meteor server, which performs the exchange
(it holds the client secret) and returns a Meteor login token. On the same DDP connection:

```json
{"msg":"method","method":"_users.getLoginTokenFromOauthCode","id":"1",
 "params":[{"code":"<CODE>","user":"<USER>","state":"<STATE>"}]}
```

- `code` and `state` come straight from the redirect in B.2.
- `user` is the account identifier the app passes alongside (the typed email; may be
  empty). The server keys the pending login by the `credentialToken` embedded in `state`.

The result is a Meteor login/resume token. Finish by promoting it to a session:

```json
{"msg":"method","method":"login","id":"2","params":[{"resume":"<LOGIN_TOKEN>"}]}
```

> Because the `code → token` exchange is server-side and PKCE keeps the `code_verifier`
> inside the app, you cannot fully replay Path B without driving the browser step. For a
> script, prefer **Path A**.

### 3. Request the QR token (both paths)

> ⚠️ **This is where the documented "no params" call is wrong.** `params:[]` is rejected
> by the server with `Match failed [400]`, and so is every other obvious shape (user id,
> gestixi id, `"arkose"`, …). The method takes **one object** argument, exactly as the
> official app sends it:

```json
{"msg":"method","method":"_users.createQrCodeTokenIfNotExists","id":"3",
 "params":[{"groupSlug":"arkose","version":"2.11.3"}]}
```

- `groupSlug` is the site (`"arkose"`); the same value keys your stored tokens under
  `user.qrCodeTokens.arkose`.
- `version` is the app version string. Send a current one; an outdated value may be
  rejected by a minimum-version check.

#### The token is returned only once, and `gestixiId` is *not* in the result

Two subtleties that the top-of-file formula hides:

1. **The server stores only `sha256(token)`** (you can see it as
   `user.qrCodeTokens.arkose.hashed`, 64 hex chars). It therefore hands back the **raw
   `token` only at the moment it generates one.** `createQrCodeTokenIfNotExists` only
   generates a token when you don't already have one. If a token already exists it returns
   a bare status and **no token**:

   ```json
   {"msg":"result","id":"3","result":{"status":"canChange"}}
   ```

   Other statuses you may see: `created` (a fresh token *is* included), `unchanged`,
   `noGestixiUser`, `noGestixiIds`, `notLoggedIn`. The official app also has messages for
   `tooSoon` (likely a rate limit on forced refreshes) and `gestixiApiError` (the turnstile
   back end did not answer); these two have not been observed directly.

   So to actually *obtain* a usable token for your own generator you must force a new one:

   ```json
   {"msg":"method","method":"_users.refreshQrCodeTokenByUserRequest","id":"4",
    "params":[{"groupSlug":"arkose","version":"2.11.3"}]}
   ```

   > ⚠️ **This replaces the token the official app is using.** Because only the hash is
   > stored, there is no way to read the existing secret back — the only way to hold a
   > valid token yourself is to mint a new one, which invalidates the previous one. The
   > phone app will then mint *its* own on next launch, invalidating yours, and so on. In
   > practice: use **one** generator per account (this app *or* the official app).

2. **`gestixiId` does not come from the QR method at all.** The result above has no
   `gestixiId`. The app reads it from your own user document, which the Meteor server
   auto-publishes after login, at `profile.gestixiIds` (an array of numbers — one per gym
   you have access to; the app uses the first):

   ```json
   {"msg":"added","collection":"users","id":"<userId>",
    "fields":{"profile":{"gestixiIds":[1234567], ...}}}
   ```

   If `gestixiIds` is empty, the app calls `_users.tryGestixiImport` (no params) to link
   your Arkose account to the Gestixi turnstile system, then re-reads the profile.

### 4. Rotating the token when it expires

Tokens are valid for **180 days** (`qrCodeTokenDaysValidity` in the server config). To
rotate before expiry, hand back the token you currently hold:

```json
{"msg":"method","method":"_users.refreshQrCodeTokenWithPreviousToken","id":"5",
 "params":[{"groupSlug":"arkose","previousToken":"<current token>","version":"2.11.3"}]}
```

This returns a new `token`, or a status of `unchanged` / `notLoggedIn` (in which case keep
the one you have). `_users.refreshQrCodeTokenByUserRequest` (above) force-rotates on
demand regardless of the current token.

### Clock, if you want to correct drift

Use **`_layout.getServerDateNow`** (not `getServerDateNow`, which does not exist on this
server) for the server's current time. The app treats it as optional and falls back to the
device clock.

That's everything: read `gestixiId` from your profile, obtain a `token`, and plug both
into the formula at the top to generate the rotating QR yourself.
