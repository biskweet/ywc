package fr.ywc.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.IOException
import java.text.DateFormat
import java.time.Instant
import java.util.Date
import java.util.concurrent.TimeUnit

data class QrCredentials(val gestixiId: String, val token: String)

/** The stored login can no longer be used; the user has to type their password again. */
class ReauthRequiredException(message: String) : Exception(message)

/**
 * Talks to the Arkose Meteor backend and keeps, in encrypted storage:
 *  - the Meteor resume token (renewed with `getNewToken` before it expires),
 *  - the SHA-256 digest of the password, used only as a fallback when the resume
 *    token has been revoked/expired, so the user only ever logs in once,
 *  - the QR credentials (gestixiId + QR token), rotated when the backend reports them
 *    as expiring or on user request,
 *  - the offset between the server clock and the device clock.
 */
class ArkoseRepository(context: Context) {

    private val prefs: SharedPreferences = openPrefs(context.applicationContext)

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    val email: String? get() = prefs.getString(K_EMAIL, null)

    val isLoggedIn: Boolean
        get() = prefs.getString(K_RESUME, null) != null || prefs.getString(K_DIGEST, null) != null

    /** The gym-access id, known even when no usable QR token is held. */
    val gestixiId: String? get() = prefs.getString(K_GESTIXI, null)

    val credentials: QrCredentials?
        get() {
            val id = prefs.getString(K_GESTIXI, null) ?: return null
            val tok = prefs.getString(K_QR_TOKEN, null) ?: return null
            return QrCredentials(id, tok)
        }

    /** serverTime - deviceTime, in ms. */
    val clockOffsetMs: Long get() = prefs.getLong(K_OFFSET, 0L)

    val lastSyncMs: Long get() = prefs.getLong(K_LAST_SYNC, 0L)

    /** First login with email + password. */
    suspend fun login(email: String, password: String): String = withContext(Dispatchers.IO) {
        val digest = QrCode.sha256Hex(password)
        DdpClient(http).use { ddp ->
            ddp.connect()
            try {
                saveSession(ddp.call("login", passwordParams(email, digest)))
            } catch (e: DdpException) {
                throw ReauthRequiredException(e.reason ?: "Login failed (${e.error})")
            }
            prefs.edit {
                putString(K_EMAIL, normalize(email))
                putString(K_DIGEST, digest)
            }
            syncClock(ddp)
            refreshQr(ddp, forceNew = false)
        }
    }

    /**
     * Reconnects with the stored session, renews tokens that are about to expire and
     * refreshes the QR credentials. [forceNewQrToken] asks the backend for a brand new
     * QR token.
     */
    suspend fun sync(forceNewQrToken: Boolean = false): String = withContext(Dispatchers.IO) {
        DdpClient(http).use { ddp ->
            ddp.connect()
            val clock = syncClock(ddp)
            val auth = authenticate(ddp)
            val qr = refreshQr(ddp, forceNewQrToken)
            listOfNotNull(auth, qr, clock).joinToString("\n")
        }
    }

    /** Forgets everything; with [keepEmail] the login form stays prefilled. */
    fun logout(keepEmail: Boolean = false) {
        val e = email
        prefs.edit {
            clear()
            if (keepEmail && e != null) putString(K_EMAIL, e)
        }
    }

    // --- Authentication / resume-token rotation -------------------------------------

    /** Returns a user-facing note when something other than a plain session resume happened. */
    private suspend fun authenticate(ddp: DdpClient): String? {
        var note: String? = null
        var ok = false
        prefs.getString(K_RESUME, null)?.let { resume ->
            try {
                saveSession(ddp.call("login", JSONObject().put("resume", resume)))
                ok = true
            } catch (e: DdpException) {
                Log.i(TAG, "Resume token rejected (${e.message}), falling back to password")
                prefs.edit { remove(K_RESUME) }
            }
        }
        if (!ok) {
            val email = prefs.getString(K_EMAIL, null)
            val digest = prefs.getString(K_DIGEST, null)
            if (email == null || digest == null) throw ReauthRequiredException("Session expired")
            try {
                saveSession(ddp.call("login", passwordParams(email, digest)))
                note = "The server ended the previous session; logged in again with the saved password."
            } catch (e: DdpException) {
                // Password changed or account locked: forget it, ask the user again.
                prefs.edit { remove(K_DIGEST) }
                throw ReauthRequiredException(e.reason ?: "Login failed (${e.error})")
            }
        }
        // Rotate the resume token well before it expires.
        val expires = prefs.getLong(K_RESUME_EXPIRES, 0L)
        if (expires != 0L && expires - System.currentTimeMillis() < RENEW_RESUME_BEFORE_MS) {
            runCatching { saveSession(ddp.call("getNewToken")) }
                .onSuccess { Log.i(TAG, "Resume token rotated") }
                .onFailure { Log.w(TAG, "getNewToken failed", it) }
        }
        return note
    }

    /** Same selector as the official app: trimmed + lowercased; `username` if there is no '@'. */
    private fun passwordParams(identifier: String, digest: String): JSONObject {
        val id = normalize(identifier)
        val user = if ('@' in id) JSONObject().put("email", id) else JSONObject().put("username", id)
        return JSONObject()
            .put("user", user)
        .put("password", JSONObject().put("digest", digest).put("algorithm", "sha-256"))
    }

    private fun normalize(identifier: String) = identifier.trim().lowercase()

    private fun saveSession(result: Any?) {
        val r = result as? JSONObject ?: throw IOException("Unexpected login result: $result")
        val token = r.optString("token").ifEmpty { throw IOException("No resume token in $r") }
        prefs.edit {
            putString(K_USER_ID, r.optString("id"))
            putString(K_RESUME, token)
            putLong(K_RESUME_EXPIRES, parseDate(r.opt("tokenExpires")) ?: 0L)
        }
    }

    // --- QR token ---------------------------------------------------------------------
    //
    // The QR methods take one object param, `{groupSlug:"arkose", version:"<app>"}`
    // (plus `previousToken` when rotating). This matches the official Arkose+ app; the
    // README's "no params" form is rejected by the server with "Match failed".
    //
    // The server stores only a hash of the QR token, so the raw token is returned exactly
    // once, when a token is (re)generated. The results carry a `status` and, when a token
    // was issued, `token` + `expirationDate`. `gestixiId` is NOT in the result — it comes
    // from the user's own profile (`profile.gestixiIds`), which the server auto-publishes.

    /** Returns a one-line, user-facing description of what happened to the QR token. */
    private suspend fun refreshQr(ddp: DdpClient, forceNew: Boolean): String {
        val gestixiId = resolveGestixiId(ddp)
            ?: throw IOException(
                "This account has no gym-access id yet. Open the official Arkose+ app once " +
                    "so it links your account to the turnstile, then try again."
            )

        val cached = credentials
        val expiry = prefs.getLong(K_QR_EXPIRES, 0L)
        val expiringSoon = expiry != 0L && expiry - System.currentTimeMillis() < RENEW_QR_BEFORE_MS

        val result: JSONObject? = when {
            forceNew -> {
                Log.i(TAG, "Forcing a brand-new QR token")
                call(ddp, "_users.refreshQrCodeTokenByUserRequest", qrParams())
            }
            cached == null -> obtainInitialToken(ddp)
            expiringSoon -> {
                Log.i(TAG, "QR token near expiry, rotating")
                call(ddp, "_users.refreshQrCodeTokenWithPreviousToken",
                    qrParams().put("previousToken", cached.token))
            }
            else -> null // token still valid; nothing to fetch
        }

        // A result with no `token` (status "unchanged"/"canChange"/…) means keep what we
        // have. On first setup `obtainInitialToken` guarantees a token or throws.
        val issued = result != null && hasToken(result)
        if (issued) {
            storeQr(result!!, gestixiId)
        } else {
            prefs.edit {
                putString(K_GESTIXI, gestixiId)
                putLong(K_LAST_SYNC, System.currentTimeMillis())
            }
        }

        val status = result?.optString("status").orEmpty()
        return when {
            forceNew && issued ->
                "The server issued a new QR token. The official app's code (if any) no longer works."
            forceNew ->
                "The server did not issue a new token (${describeStatus(status)}). Still showing the current code."
            cached == null ->
                "Got a QR token for this account. If the official app was in use, its code no longer works."
            expiringSoon && issued -> "QR token was close to expiry and has been renewed."
            expiringSoon ->
                "QR token is close to expiry but the server kept it (${describeStatus(status)})."
            else -> "QR token still valid until ${formatDate(expiry)}; nothing to change."
        }
    }

    /** Human-readable meaning of the `status` field returned by the QR methods. */
    private fun describeStatus(status: String): String = when (status) {
        "" -> "no status given"
        "unchanged" -> "unchanged: the current token stays valid"
        "canChange" -> "a token already exists"
        "tooSoon" -> "too soon since the last new token, try again later"
        "notLoggedIn" -> "the server considers this session logged out"
        "noGestixiUser", "noGestixiIds" -> "no gym-access account is linked"
        "gestixiApiError" -> "the turnstile system did not answer"
        else -> "status \"$status\""
    }

    private fun formatDate(ms: Long): String =
        if (ms == 0L) "an unknown date"
        else DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(ms))

    /**
     * First-time acquisition. `createQrCodeTokenIfNotExists` only returns a token when it
     * actually creates one; if the account already has a token (status "canChange"), the
     * server won't hand the existing secret back, so we request a fresh one.
     *
     * Requesting a fresh token **invalidates the token the official app holds**.
     */
    private suspend fun obtainInitialToken(ddp: DdpClient): JSONObject {
        val created = call(ddp, "_users.createQrCodeTokenIfNotExists", qrParams())
        if (hasToken(created)) return created
        Log.i(TAG, "Token exists server-side (status=${created.optString("status")}); requesting our own")
        val fresh = call(ddp, "_users.refreshQrCodeTokenByUserRequest", qrParams())
        if (!hasToken(fresh)) {
            throw IOException("Server did not return a QR token (status=${fresh.optString("status")})")
        }
        return fresh
    }

    private suspend fun call(ddp: DdpClient, method: String, param: JSONObject): JSONObject =
        ddp.call(method, param) as? JSONObject
            ?: throw IOException("Unexpected result from $method")

    private fun qrParams() = JSONObject()
        .put("groupSlug", GROUP_SLUG)
        .put("version", QR_CLIENT_VERSION)

    private fun hasToken(r: JSONObject) = r.optString("token").isNotEmpty()

    private fun storeQr(r: JSONObject, gestixiId: String) {
        val token = r.optString("token")
        // Validity is 180 days; fall back to that if the result carries no usable date.
        val expiry = parseDate(r.opt("expirationDate"))
            ?: (System.currentTimeMillis() + QR_VALIDITY_MS)
        prefs.edit {
            putString(K_GESTIXI, gestixiId)
            putString(K_QR_TOKEN, token)
            putLong(K_QR_EXPIRES, expiry)
            putLong(K_LAST_SYNC, System.currentTimeMillis())
        }
    }

    /** Reads `profile.gestixiIds[0]` from the published user doc; imports it if missing. */
    private suspend fun resolveGestixiId(ddp: DdpClient): String? {
        val uid = prefs.getString(K_USER_ID, null)
        fun fromDoc(doc: JSONObject?): String? =
            doc?.optJSONObject("profile")?.optJSONArray("gestixiIds")
                ?.takeIf { it.length() > 0 }?.get(0)?.toString()

        if (uid != null) {
            fromDoc(ddp.awaitUserDoc(uid, "profile"))?.let { return it }
            // No linked gym-access id: the official app calls this on login to import it.
            runCatching { ddp.call("_users.tryGestixiImport") }
                .onFailure { Log.w(TAG, "tryGestixiImport failed", it) }
            fromDoc(ddp.awaitUserDoc(uid, "profile", timeoutMs = 8000))?.let { return it }
        }
        return prefs.getString(K_GESTIXI, null) // last resort: a value from a previous sync
    }

    // --- Clock ----------------------------------------------------------------------

    /** Returns a user-facing note when the phone clock is noticeably off, else null. */
    private suspend fun syncClock(ddp: DdpClient): String? =
        runCatching {
            val t0 = System.currentTimeMillis()
            val server = parseDate(ddp.call("_layout.getServerDateNow")) ?: return@runCatching null
            val t1 = System.currentTimeMillis()
            val offset = server - (t0 + t1) / 2
            // Ignore absurd values (e.g. if the method returns something unexpected).
            if (kotlin.math.abs(offset) >= 24 * 3600_000L) return@runCatching null
            prefs.edit { putLong(K_OFFSET, offset) }
            if (kotlin.math.abs(offset) >= CLOCK_NOTE_THRESHOLD_MS)
                "Phone clock is %.1f s %s the server; the QR uses server time."
                    .format(kotlin.math.abs(offset) / 1000.0, if (offset > 0) "behind" else "ahead of")
            else null
        }.onFailure { Log.w(TAG, "getServerDateNow failed", it) }.getOrNull()

    /** Accepts `{"$date": ms}`, epoch ms numbers and ISO-8601 strings. */
    private fun parseDate(v: Any?): Long? = when (v) {
        is JSONObject -> parseDate(v.opt("\$date"))
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: runCatching { Instant.parse(v).toEpochMilli() }.getOrNull()
        else -> null
    }

    companion object {
        private const val TAG = "ArkoseRepository"
        private const val RENEW_RESUME_BEFORE_MS = 30L * 24 * 3600_000 // Meteor default lifetime is 90 days
        private const val QR_VALIDITY_MS = 180L * 24 * 3600_000 // server config: qrCodeTokenDaysValidity = 180
        private const val RENEW_QR_BEFORE_MS = 7L * 24 * 3600_000 // rotate a week before expiry
        private const val CLOCK_NOTE_THRESHOLD_MS = 2_000L // mention clock drift above this

        // Params the official Arkose+ app sends with the QR methods.
        private const val GROUP_SLUG = "arkose"
        private const val QR_CLIENT_VERSION = "2.11.3"

        private const val K_EMAIL = "email"
        private const val K_DIGEST = "password_digest"
        private const val K_USER_ID = "user_id"
        private const val K_RESUME = "resume_token"
        private const val K_RESUME_EXPIRES = "resume_expires"
        private const val K_GESTIXI = "gestixi_id"
        private const val K_QR_TOKEN = "qr_token"
        private const val K_QR_EXPIRES = "qr_expires"
        private const val K_OFFSET = "clock_offset"
        private const val K_LAST_SYNC = "last_sync"

        private const val PREFS = "arkose_secure"

        private fun openPrefs(ctx: Context): SharedPreferences {
            fun create() = EncryptedSharedPreferences.create(
                ctx, PREFS,
                MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
            return try {
                create()
            } catch (e: Exception) {
                // Keystore key lost (e.g. restored device): wipe and start over.
                Log.w(TAG, "Encrypted prefs unreadable, resetting", e)
                ctx.deleteSharedPreferences(PREFS)
                create()
            }
        }
    }
}
