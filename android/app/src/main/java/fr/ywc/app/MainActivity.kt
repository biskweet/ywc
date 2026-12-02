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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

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

@Composable
private fun QrScreen(
    state: UiState,
    onRefresh: (forceNewQrToken: Boolean) -> Unit,
    onLogout: () -> Unit,
) {
    val activity = androidx.compose.ui.platform.LocalContext.current as? MainActivity
    DisposableEffect(Unit) {
        activity?.setScanMode(true)
        onDispose { activity?.setScanMode(false) }
    }

    // Server-corrected clock, ticking a few times per second for the countdown.
    var now by remember { mutableLongStateOf(System.currentTimeMillis() + state.clockOffsetMs) }
    LaunchedEffect(state.clockOffsetMs) {
        while (true) {
            now = System.currentTimeMillis() + state.clockOffsetMs
            delay(200)
        }
    }
    val boundary = QrCode.boundary(now)
    val creds = state.credentials
    // Recomputed only when the 10 s window (or the token) changes.
    val bitmap = remember(creds, boundary) {
        creds?.let { QrCode.render(QrCode.payload(it.gestixiId, it.token, now)).asImageBitmap() }
    }
    val msLeft = (boundary * 1000 - now).coerceIn(0, QrCode.WINDOW_MS)

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(state.email ?: "", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(16.dp))
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = "Gym entry QR code",
                filterQuality = FilterQuality.None,
                modifier = Modifier.fillMaxWidth().aspectRatio(1f).background(Color.White).padding(12.dp),
            )
            Spacer(Modifier.height(12.dp))
            LinearProgressIndicator(
                progress = { msLeft.toFloat() / QrCode.WINDOW_MS },
                modifier = Modifier.fillMaxWidth(),
            )
            Text("New code in ${(msLeft + 999) / 1000} s", style = MaterialTheme.typography.bodySmall)
        } else {
            CircularProgressIndicator()
            Text("Fetching your QR token…")
        }
        Spacer(Modifier.height(16.dp))
        if (state.busy) Text("Syncing…", style = MaterialTheme.typography.bodySmall)
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { onRefresh(false) }, enabled = !state.busy) { Text("Sync") }
            TextButton(onClick = { onRefresh(true) }, enabled = !state.busy) { Text("New token") }
            TextButton(onClick = onLogout) { Text("Log out") }
        }
    }
}
