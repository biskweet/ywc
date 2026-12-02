package fr.ywc.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class UiState(
    val loggedIn: Boolean = false,
    val email: String? = null,
    val credentials: QrCredentials? = null,
    val clockOffsetMs: Long = 0,
    val busy: Boolean = false,
    val error: String? = null,
    val lastSyncMs: Long = 0,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = ArkoseRepository(app)
    private val _state = MutableStateFlow(snapshot())
    val state: StateFlow<UiState> = _state

    private var syncLoop: Job? = null

    private fun snapshot(busy: Boolean = false, error: String? = null) = UiState(
        loggedIn = repo.isLoggedIn,
        email = repo.email,
        credentials = repo.credentials,
        clockOffsetMs = repo.clockOffsetMs,
        busy = busy,
        error = error,
        lastSyncMs = repo.lastSyncMs,
    )

    fun login(email: String, password: String) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            val error = runCatching { repo.login(email.trim(), password) }
                .exceptionOrNull()?.let { describe(it) }
            if (error != null) repo.logout(keepEmail = true)
            _state.value = snapshot(error = error)
            if (error == null) onForeground()
        }
    }

    /**
     * While the app is in the foreground: sync now if the last sync is old, then every
     * [SYNC_INTERVAL_MS]; retry sooner after a failure. The QR keeps being generated
     * offline from the cached credentials in the meantime.
     */
    fun onForeground() {
        if (syncLoop?.isActive == true) return
        syncLoop = viewModelScope.launch {
            while (isActive && repo.isLoggedIn) {
                val age = System.currentTimeMillis() - repo.lastSyncMs
                if (age >= SYNC_INTERVAL_MS || repo.credentials == null) {
                    if (!doSync(forceNew = false)) {
                        delay(RETRY_MS)
                        continue
                    }
                }
                delay(SYNC_INTERVAL_MS - (System.currentTimeMillis() - repo.lastSyncMs).coerceIn(0, SYNC_INTERVAL_MS))
            }
        }
    }

    fun onBackground() {
        syncLoop?.cancel()
        syncLoop = null
    }

    fun refreshNow(forceNewQrToken: Boolean) {
        if (_state.value.busy) return
        viewModelScope.launch { doSync(forceNewQrToken) }
    }

    fun logout() {
        onBackground()
        repo.logout()
        _state.value = snapshot()
    }

    private suspend fun doSync(forceNew: Boolean): Boolean {
        _state.update { it.copy(busy = true, error = null) }
        val e = runCatching { repo.sync(forceNew) }.exceptionOrNull()
        if (e is ReauthRequiredException) repo.logout(keepEmail = true)
        _state.value = snapshot(error = e?.let { describe(it) })
        return e == null
    }

    private fun describe(e: Throwable): String = when (e) {
        is ReauthRequiredException -> "Please log in again: ${e.message}"
        is DdpException -> e.message ?: "Server error ${e.error}"
        else -> "Offline? ${e.message ?: e.javaClass.simpleName}"
    }

    companion object {
        private const val SYNC_INTERVAL_MS = 30 * 60_000L
        private const val RETRY_MS = 60_000L
    }
}
