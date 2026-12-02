package fr.ywc.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    val state by vm.state.collectAsStateWithLifecycle()
                    if (state.loggedIn) {
                        QrScreen(state, vm::refreshNow, vm::logout)
                    } else {
                        LoginScreen(state, vm::login)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        vm.onForeground()
    }

    override fun onStop() {
        vm.onBackground()
        super.onStop()
    }

    /** Full brightness + screen on while the QR is shown, so the turnstile can read it. */
    fun setScanMode(on: Boolean) {
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) 1f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}

@Composable
private fun LoginScreen(state: UiState, onLogin: (String, String) -> Unit) {
    var email by rememberSaveable { mutableStateOf(state.email ?: "") }
    var password by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Yes We Climb", style = MaterialTheme.typography.headlineMedium)
        Text("Log in with your Arkose account", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = email, onValueChange = { email = it }, label = { Text("Email or username") },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = password, onValueChange = { password = it }, label = { Text("Password") },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = { onLogin(email, password) },
            enabled = !state.busy && email.isNotBlank() && password.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (state.busy) CircularProgressIndicator(Modifier.height(20.dp)) else Text("Log in")
        }
        state.error?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = MaterialTheme.colorScheme.error)
        }
    }
}

/**
 * The code itself, its countdown and the bright-screen mode. Only composed while the user
 * has asked to see the code, so brightness and per-frame redraws stop when it's hidden.
 */
@Composable
private fun QrPanel(state: UiState) {
    val activity = androidx.compose.ui.platform.LocalContext.current as? MainActivity
    DisposableEffect(Unit) {
        activity?.setScanMode(true)
        onDispose { activity?.setScanMode(false) }
    }

    // Server-corrected clock, updated every frame so the countdown bar shrinks smoothly.
    var now by remember { mutableLongStateOf(System.currentTimeMillis() + state.clockOffsetMs) }
    LaunchedEffect(state.clockOffsetMs) {
        while (true) {
            withFrameMillis { now = System.currentTimeMillis() + state.clockOffsetMs }
        }
    }
    val boundary = QrCode.boundary(now)
    val creds = state.credentials
    // Recomputed only when the 10 s window (or the token) changes. Without a token we
    // show a zeroed placeholder code, like the official app.
    val bitmap = remember(creds, state.gestixiId, if (creds != null) boundary else 0L) {
        val content = creds?.let { QrCode.payload(it.gestixiId, it.token, now) }
            ?: QrCode.zeroPayload(state.gestixiId)
        QrCode.render(content).asImageBitmap()
    }
    val msLeft = (boundary * 1000 - now).coerceIn(0, QrCode.WINDOW_MS)
    val small = MaterialTheme.typography.bodySmall

    Image(
        bitmap = bitmap,
        contentDescription = if (creds != null) "Gym entry QR code" else "Placeholder QR code (no token)",
        filterQuality = FilterQuality.None,
        modifier = Modifier.fillMaxWidth().aspectRatio(1f).background(Color.White).padding(12.dp),
    )
    Spacer(Modifier.height(12.dp))
    if (creds != null) {
        LinearProgressIndicator(
            progress = { msLeft.toFloat() / QrCode.WINDOW_MS },
            modifier = Modifier.fillMaxWidth(),
            // No gap/stop dot: a plain bar reads better as a shrinking timer.
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
        Text("New code in ${(msLeft + 999) / 1000} s", style = small)
    } else {
        Text(
            if (state.busy) "Fetching your QR token…"
            else "No QR token: this placeholder code will not open the turnstile. Press Sync to try again.",
            style = small, textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun QrScreen(
    state: UiState,
    onRefresh: (forceNewQrToken: Boolean) -> Unit,
    onLogout: () -> Unit,
) {
    // The code is hidden until asked for, and hidden again whenever the app leaves the screen.
    var showQr by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { showQr = false }
    val creds = state.credentials

    var confirmNewToken by remember { mutableStateOf(false) }
    var confirmLogout by remember { mutableStateOf(false) }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    val small = MaterialTheme.typography.bodySmall

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(state.email ?: "", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(16.dp))
        if (showQr) {
            QrPanel(state)
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { showQr = false }, modifier = Modifier.fillMaxWidth()) {
                Text("Hide QR code")
            }
        } else {
            Button(
                onClick = { showQr = true },
                modifier = Modifier.fillMaxWidth().height(64.dp),
            ) { Text("Show QR code", style = MaterialTheme.typography.titleMedium) }
            if (creds == null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    if (state.busy) "Fetching your QR token…" else "No QR token yet: press Sync.",
                    style = small, textAlign = TextAlign.Center,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        if (state.busy) Text("Syncing…", style = small)
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
        state.info?.let { Text(it, style = small, textAlign = TextAlign.Center) }
        if (state.lastSyncMs != 0L) {
            Text(
                "Last sync: " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                    .format(Date(state.lastSyncMs)),
                style = small, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { onRefresh(false) }, enabled = !state.busy) { Text("Sync") }
            TextButton(onClick = { confirmNewToken = true }, enabled = !state.busy) { Text("New token") }
            TextButton(onClick = { confirmLogout = true }) { Text("Log out") }
        }
        TextButton(onClick = { showHelp = !showHelp }) {
            Text(if (showHelp) "Hide help" else "What do these buttons do?", style = small)
        }
        if (showHelp) {
            Text(
                "The code changes every 10 s and is computed on this phone, so it works offline.\n\n" +
                    "Sync: checks in with the server now (the app also does this every 30 min " +
                    "while open). It corrects the clock, keeps you logged in and renews the QR " +
                    "token only if it is close to expiry. Your current code keeps working.\n\n" +
                    "New token: asks the server for a brand-new QR token. Only one app can hold a " +
                    "working token per account, so the official Arkose+ app's code stops working.\n\n" +
                    "Log out: forgets your session, saved password and QR token on this phone.",
                style = small,
            )
        }
    }

    if (confirmNewToken) {
        AlertDialog(
            onDismissRequest = { confirmNewToken = false },
            title = { Text("Get a new QR token?") },
            text = {
                Text(
                    "Use this if your current code is refused at the turnstile. The server " +
                        "keeps only one working token per account: the official Arkose+ app's " +
                        "code (and any older code here) will stop working. If you open the " +
                        "official app later and it gets its own new token, this one stops working."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmNewToken = false; onRefresh(true) }) { Text("Get new token") }
            },
            dismissButton = { TextButton(onClick = { confirmNewToken = false }) { Text("Cancel") } },
        )
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("Log out?") },
            text = {
                Text(
                    "This deletes the session, saved password and QR token from this phone. " +
                        "You will need your password to log in again, and logging in fetches a new " +
                        "QR token, which stops the official app's code from working."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmLogout = false; onLogout() }) { Text("Log out") }
            },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("Cancel") } },
        )
    }
}
