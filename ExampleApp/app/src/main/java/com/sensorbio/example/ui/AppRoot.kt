package com.sensorbio.example.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sensorbio.example.Creds
import com.sensorbio.example.SdkTokenExchange
import com.sensorbio.example.SdkTokenRecord
import com.sensorbio.sensorbiosdk.SensorBioSDK
import com.sensorbio.sensorbiosdk.datatypes.SB_HydrateSessionResult
import com.sensorbio.sensorbiosdk.datatypes.SB_SDKCredentials
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Top-level gate: observe the SDK's `session`. Null → signed out (auth). Non-null → the main app.
 * Mirrors the iOS sample's `ContentView` switching on `sensorBio.session`.
 *
 * The whole session integration is here (SB-2974): `hydrateSession()` on every foreground, and one
 * re-register function called from both places a session can turn out to be over.
 */
@Composable
fun AppRoot() {
    val context = LocalContext.current
    val session by SensorBioSDK.session.collectAsStateWithLifecycle()

    // On launch and every foreground: ask the SDK to check the session with the server. It loads the
    // white-label settings as it goes, and answers NeedsRegistration when there is no session or the
    // server said it is dead — in which case it has already dropped the dead credential.
    LifecycleStartEffect(Unit) {
        val check = CoroutineScope(Dispatchers.Main).launch {
            if (SensorBioSDK.hydrateSession() is SB_HydrateSessionResult.NeedsRegistration) {
                reRegister(context)
            }
        }
        onStopOrDispose { check.cancel() }
    }

    // A session that dies later, mid-use: same answer. Only your backend can mint the fresh sdk_token
    // a new session needs, so the SDK reports and your app re-registers.
    LaunchedEffect(Unit) {
        SensorBioSDK.reauthenticationRequired.collect { reRegister(context) }
    }

    val current = session
    if (current == null) {
        AuthScreen()
    } else {
        MainScaffold(usernameOrEmail = current.username.ifBlank { current.email })
    }
}

/**
 * Mint a fresh single-use token and register the same user again. `registerUser` is
 * register-or-login, so this returns them to their own data — no sign-out, no re-pairing.
 *
 * In your app the mint is a call to your own backend and the user id comes from your own user store.
 * This sample plays both parts from [Creds]; with nothing saved there, it leaves `session` null and
 * the Register screen shows.
 */
private suspend fun reRegister(context: android.content.Context) {
    val creds = Creds.from(context)
    if (creds.sdkKey().isBlank() || creds.userId().isBlank()) return
    runCatching {
        val token = SdkTokenExchange.mintToken(creds.sdkKey())
        SdkTokenRecord.record(token)
        creds.saveOrgId(token.organizationId)
        SensorBioSDK.sdkCredentials = SB_SDKCredentials(
            organizationId = token.organizationId,
            sdkToken = token.sdkToken,
        )
        SensorBioSDK.registerUser(userId = creds.userId())
    }.onFailure {
        // Couldn't reach the exchange, or it refused. The session stays null and the Register screen
        // shows, which is where a user can retry.
        android.util.Log.w("ExampleApp", "Re-register failed: ${it.message}")
    }
}
