package com.haise.jiyu.ui.security

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.haise.jiyu.R
import com.haise.jiyu.security.AppLockManager
import com.haise.jiyu.security.PrivacySessionTracker
import com.haise.jiyu.ui.theme.CardBorder
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.ui.theme.themedSurface
import compose.icons.TablerIcons
import compose.icons.tablericons.Backspace
import compose.icons.tablericons.Fingerprint
import compose.icons.tablericons.Lock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** CompositionLocal exposing the singleton [PrivacySessionTracker] without widening VM constructors. */
val LocalPrivacySessionTracker = staticCompositionLocalOf<PrivacySessionTracker?> { null }

internal fun Context.findFragmentActivity(): FragmentActivity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is FragmentActivity) return current
        current = current.baseContext
    }
    return null
}

internal fun canUseBiometricUnlock(context: Context): Boolean {
    val manager = BiometricManager.from(context)
    return manager.canAuthenticate(BIOMETRIC_STRONG or BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS
}

@Composable
fun AppLockOverlay(
    appLockManager: AppLockManager,
    biometricEnabled: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val biometricTitle = stringResource(R.string.app_lock_biometric_title)
    val biometricSubtitle = stringResource(R.string.app_lock_biometric_subtitle)
    val usePinLabel = stringResource(R.string.app_lock_use_pin)
    val deleteDesc = stringResource(R.string.app_lock_delete_digit)
    val biometricDesc = stringResource(R.string.app_lock_biometric_desc)

    val lockoutUntilMs by appLockManager.lockoutUntilMs.collectAsStateWithLifecycle()
    var enteredPin by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var verifying by remember { mutableStateOf(false) }
    var remainingSec by remember { mutableLongStateOf(0L) }

    val biometricAvailable = remember(context) { canUseBiometricUnlock(context) }
    val showBiometric = biometricEnabled && biometricAvailable

    val wrongPinMsg = stringResource(R.string.app_lock_wrong_pin)
    val lockedOutFormat = stringResource(R.string.app_lock_locked_out)

    // Back must never bypass the lock screen; send the task to background instead.
    BackHandler(enabled = true) {
        context.findFragmentActivity()?.moveTaskToBack(true)
    }

    LaunchedEffect(lockoutUntilMs) {
        while (true) {
            val remMs = appLockManager.remainingLockoutMs()
            remainingSec = if (remMs > 0L) (remMs + 999L) / 1_000L else 0L
            if (remMs <= 0L) break
            delay(500L)
        }
    }

    val launchBiometric = remember(context, biometricTitle, biometricSubtitle, usePinLabel) {
        {
            val activity = context.findFragmentActivity()
            if (activity != null && showBiometric) {
                val executor = ContextCompat.getMainExecutor(activity)
                val prompt = BiometricPrompt(
                    activity,
                    executor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            appLockManager.unlockWithBiometric()
                        }
                    },
                )
                val promptInfo = BiometricPrompt.PromptInfo.Builder()
                    .setTitle(biometricTitle)
                    .setSubtitle(biometricSubtitle)
                    .setAllowedAuthenticators(BIOMETRIC_STRONG or BIOMETRIC_WEAK)
                    .setNegativeButtonText(usePinLabel)
                    .build()
                prompt.authenticate(promptInfo)
            }
        }
    }

    LaunchedEffect(showBiometric) {
        if (showBiometric) launchBiometric()
    }

    fun submitPin() {
        if (verifying || remainingSec > 0L || enteredPin.length < 4) return
        val candidate = enteredPin
        verifying = true
        scope.launch {
            val ok = appLockManager.verifyAndUnlock(candidate)
            verifying = false
            if (!ok) {
                enteredPin = ""
                val remMs = appLockManager.remainingLockoutMs()
                errorMessage = if (remMs > 0L) {
                    val secs = (remMs + 999L) / 1_000L
                    String.format(lockedOutFormat, secs)
                } else {
                    wrongPinMsg
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .screenCanvas()
            .systemBarsPadding()
            .padding(horizontal = 24.dp, vertical = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(GlowViolet.copy(alpha = 0.16f))
                    .border(1.dp, GlowViolet.copy(alpha = 0.45f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = TablerIcons.Lock,
                    contentDescription = null,
                    tint = GlowViolet,
                    modifier = Modifier.size(30.dp),
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = stringResource(R.string.app_lock_title),
                    color = TextPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.app_lock_subtitle),
                    color = TextSecondary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
            }

            // PIN dots indicator (up to 8 numeric digits).
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.height(24.dp),
            ) {
                val dotCount = maxOf(4, enteredPin.length)
                repeat(dotCount) { index ->
                    val filled = index < enteredPin.length
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(if (filled) GlowViolet else Color.Transparent)
                            .border(
                                width = 1.5.dp,
                                color = if (filled) GlowViolet else TextSecondary.copy(alpha = 0.55f),
                                shape = CircleShape,
                            ),
                    )
                }
            }

            val statusText = when {
                remainingSec > 0L -> String.format(lockedOutFormat, remainingSec)
                else -> errorMessage
            }
            Text(
                text = statusText.orEmpty(),
                color = MaterialTheme.colorScheme.error,
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.height(20.dp),
            )

            // 3x4 tactile numeric keypad
            val keypadRows = listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf("bio", "0", "del"),
            )
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                keypadRows.forEach { row ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        row.forEach { key ->
                            when (key) {
                                "bio" -> {
                                    if (showBiometric) {
                                        KeypadButton(
                                            enabled = !verifying,
                                            onClick = launchBiometric,
                                            description = biometricDesc,
                                        ) {
                                            Icon(
                                                TablerIcons.Fingerprint,
                                                contentDescription = null,
                                                tint = GlowViolet,
                                                modifier = Modifier.size(26.dp),
                                            )
                                        }
                                    } else {
                                        Spacer(Modifier.size(72.dp))
                                    }
                                }
                                "del" -> {
                                    KeypadButton(
                                        enabled = enteredPin.isNotEmpty() && !verifying,
                                        onClick = {
                                            enteredPin = enteredPin.dropLast(1)
                                            errorMessage = null
                                        },
                                        description = deleteDesc,
                                    ) {
                                        Icon(
                                            TablerIcons.Backspace,
                                            contentDescription = null,
                                            tint = TextPrimary,
                                            modifier = Modifier.size(24.dp),
                                        )
                                    }
                                }
                                else -> {
                                    KeypadButton(
                                        enabled = !verifying && remainingSec <= 0L && enteredPin.length < MAX_NUMERIC_PIN_LENGTH,
                                        onClick = {
                                            enteredPin += key
                                            errorMessage = null
                                        },
                                        description = key,
                                    ) {
                                        Text(
                                            text = key,
                                            color = TextPrimary,
                                            fontSize = 24.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Button(
                onClick = ::submitPin,
                enabled = enteredPin.length >= 4 && !verifying && remainingSec <= 0L,
                modifier = Modifier.fillMaxWidth(0.72f).height(48.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GlowViolet),
            ) {
                Text(
                    text = stringResource(R.string.app_lock_unlock_button),
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            if (showBiometric) {
                TextButton(onClick = launchBiometric) {
                    Text(
                        text = stringResource(R.string.app_lock_use_biometric),
                        color = GlowViolet,
                        fontSize = 13.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun KeypadButton(
    enabled: Boolean,
    onClick: () -> Unit,
    description: String,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(CircleShape)
            .themedSurface(CircleShape)
            .border(1.dp, CardBorder, CircleShape)
            .semantics { contentDescription = description }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

internal const val MAX_NUMERIC_PIN_LENGTH = 8
