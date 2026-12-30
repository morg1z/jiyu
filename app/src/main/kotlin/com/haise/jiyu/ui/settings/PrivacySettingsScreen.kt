package com.haise.jiyu.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.haise.jiyu.R
import com.haise.jiyu.settings.AutoIncognitoNsfw
import com.haise.jiyu.settings.ScreenshotPolicy
import com.haise.jiyu.ui.security.MAX_NUMERIC_PIN_LENGTH
import com.haise.jiyu.ui.security.canUseBiometricUnlock
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.screenCanvas
import kotlinx.coroutines.launch

private enum class PinDialogMode { ENABLE, CHANGE, DISABLE }

@Composable
fun PrivacySettingsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val biometricSupported = remember(context) { canUseBiometricUnlock(context) }

    val appLockEnabled by viewModel.appLockEnabled.collectAsStateWithLifecycle()
    val appLockBiometric by viewModel.appLockBiometric.collectAsStateWithLifecycle()
    val appLockTimeoutSec by viewModel.appLockTimeoutSec.collectAsStateWithLifecycle()
    val screenshotPolicy by viewModel.screenshotPolicy.collectAsStateWithLifecycle()
    val globalIncognito by viewModel.globalIncognito.collectAsStateWithLifecycle()
    val autoIncognitoNsfw by viewModel.autoIncognitoNsfw.collectAsStateWithLifecycle()
    val isAdult by viewModel.isAdult.collectAsStateWithLifecycle()
    val crashReporting by viewModel.crashReporting.collectAsStateWithLifecycle()

    var pinDialogMode by remember { mutableStateOf<PinDialogMode?>(null) }

    Scaffold(containerColor = Color.Transparent, contentWindowInsets = WindowInsets(0, 0, 0, 0)) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .screenCanvas()
                .padding(innerPadding),
        ) {
            SettingsSubScreenHeader(
                title = stringResource(R.string.settings_privacy_security_title),
                onBack = onBack,
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
            ) {
                // ── App Lock ──────────────────────────────────────────────────
                SettingsSection(title = stringResource(R.string.settings_privacy_applock_section)) {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_privacy_applock_enable),
                        description = stringResource(R.string.settings_privacy_applock_enable_desc),
                        checked = appLockEnabled,
                        onCheckedChange = { enable ->
                            pinDialogMode = if (enable) PinDialogMode.ENABLE else PinDialogMode.DISABLE
                        },
                    )
                    if (appLockEnabled) {
                        OutlinedButton(
                            onClick = { pinDialogMode = PinDialogMode.CHANGE },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        ) {
                            Text(stringResource(R.string.settings_privacy_applock_change_pin), color = Violet)
                        }
                        if (biometricSupported) {
                            SettingsToggleRow(
                                title = stringResource(R.string.settings_privacy_applock_biometric),
                                description = stringResource(R.string.settings_privacy_applock_biometric_desc),
                                checked = appLockBiometric,
                                onCheckedChange = viewModel::setAppLockBiometric,
                            )
                        }
                        Text(
                            text = stringResource(R.string.settings_privacy_applock_timeout_title),
                            color = TextSecondary,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                        val timeoutOptions = listOf(
                            0 to stringResource(R.string.settings_privacy_timeout_immediate),
                            30 to stringResource(R.string.settings_privacy_timeout_30s),
                            60 to stringResource(R.string.settings_privacy_timeout_1m),
                            300 to stringResource(R.string.settings_privacy_timeout_5m),
                        )
                        timeoutOptions.forEach { (seconds, label) ->
                            GlassRadioRow(
                                label = label,
                                selected = appLockTimeoutSec == seconds,
                                onClick = { viewModel.setAppLockTimeoutSec(seconds) },
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ── Screenshot / Recents protection (FLAG_SECURE) ─────────────
                SettingsSection(title = stringResource(R.string.settings_privacy_screenshot_section)) {
                    val policyOptions = listOf(
                        ScreenshotPolicy.ALLOW to stringResource(R.string.settings_privacy_screenshot_allow),
                        ScreenshotPolicy.BLOCK_NSFW to stringResource(R.string.settings_privacy_screenshot_block_nsfw),
                        ScreenshotPolicy.BLOCK_INCOGNITO to stringResource(R.string.settings_privacy_screenshot_block_incognito),
                        ScreenshotPolicy.BLOCK_ALL to stringResource(R.string.settings_privacy_screenshot_block_all),
                    )
                    policyOptions.forEach { (policy, label) ->
                        GlassRadioRow(
                            label = label,
                            selected = screenshotPolicy == policy,
                            onClick = { viewModel.setScreenshotPolicy(policy) },
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ── Global & Auto-NSFW Incognito ──────────────────────────────
                SettingsSection(title = stringResource(R.string.settings_privacy_incognito_section)) {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_privacy_global_incognito),
                        description = stringResource(R.string.settings_privacy_global_incognito_desc),
                        checked = globalIncognito,
                        onCheckedChange = viewModel::setGlobalIncognito,
                    )
                    Text(
                        text = stringResource(R.string.settings_privacy_auto_incognito_nsfw),
                        color = TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    val autoOptions = listOf(
                        AutoIncognitoNsfw.OFF to stringResource(R.string.settings_privacy_auto_incognito_off),
                        AutoIncognitoNsfw.ASK to stringResource(R.string.settings_privacy_auto_incognito_ask),
                        AutoIncognitoNsfw.ALWAYS to stringResource(R.string.settings_privacy_auto_incognito_always),
                    )
                    autoOptions.forEach { (mode, label) ->
                        GlassRadioRow(
                            label = label,
                            selected = autoIncognitoNsfw == mode,
                            onClick = { viewModel.setAutoIncognitoNsfw(mode) },
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ── Content & diagnostics (moved from AboutSettingsScreen) ────
                SettingsSection(title = stringResource(R.string.settings_privacy_content_section)) {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_privacy_adult),
                        description = stringResource(R.string.settings_privacy_adult_desc),
                        checked = isAdult,
                        onCheckedChange = viewModel::setIsAdult,
                    )
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_privacy_crash),
                        description = stringResource(R.string.settings_privacy_crash_desc),
                        checked = crashReporting,
                        onCheckedChange = viewModel::setCrashReporting,
                    )
                }

                Spacer(Modifier.height(dockContentBottomPadding()))
            }
        }
    }

    val invalidMsg = stringResource(R.string.settings_privacy_pin_invalid)
    val mismatchMsg = stringResource(R.string.settings_privacy_pin_mismatch)
    val wrongMsg = stringResource(R.string.app_lock_wrong_pin)

    pinDialogMode?.let { mode ->
        PinActionDialog(
            mode = mode,
            onDismiss = { pinDialogMode = null },
            onSubmit = { currentPin, newPin, confirmPin, onError ->
                scope.launch {
                    when (mode) {
                        PinDialogMode.ENABLE -> {
                            if (newPin.length !in 4..MAX_NUMERIC_PIN_LENGTH || !newPin.all(Char::isDigit)) {
                                onError(invalidMsg)
                            } else if (newPin != confirmPin) {
                                onError(mismatchMsg)
                            } else if (viewModel.enableAppLock(newPin)) {
                                pinDialogMode = null
                            } else {
                                onError(invalidMsg)
                            }
                        }
                        PinDialogMode.CHANGE -> {
                            if (newPin.length !in 4..MAX_NUMERIC_PIN_LENGTH || !newPin.all(Char::isDigit)) {
                                onError(invalidMsg)
                            } else if (newPin != confirmPin) {
                                onError(mismatchMsg)
                            } else if (viewModel.changeAppLockPin(currentPin, newPin)) {
                                pinDialogMode = null
                            } else {
                                onError(wrongMsg)
                            }
                        }
                        PinDialogMode.DISABLE -> {
                            if (viewModel.disableAppLock(currentPin)) {
                                pinDialogMode = null
                            } else {
                                onError(wrongMsg)
                            }
                        }
                    }
                }
            },
        )
    }
}

@Composable
private fun PinActionDialog(
    mode: PinDialogMode,
    onDismiss: () -> Unit,
    onSubmit: (
        currentPin: String,
        newPin: String,
        confirmPin: String,
        onError: (String) -> Unit,
    ) -> Unit,
) {
    var currentPin by remember { mutableStateOf("") }
    var newPin by remember { mutableStateOf("") }
    var confirmPin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    val titleRes = when (mode) {
        PinDialogMode.ENABLE -> R.string.settings_privacy_pin_setup_title
        PinDialogMode.CHANGE -> R.string.settings_privacy_applock_change_pin
        PinDialogMode.DISABLE -> R.string.settings_privacy_pin_disable_title
    }
    val numericKeyboard = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
    val filterDigits: (String) -> String = { raw -> raw.filter(Char::isDigit).take(MAX_NUMERIC_PIN_LENGTH) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(titleRes)) },
        text = {
            Column {
                if (mode == PinDialogMode.CHANGE || mode == PinDialogMode.DISABLE) {
                    OutlinedTextField(
                        value = currentPin,
                        onValueChange = { currentPin = filterDigits(it); error = null },
                        label = { Text(stringResource(R.string.settings_privacy_pin_current_label)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = numericKeyboard,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                }
                if (mode == PinDialogMode.ENABLE || mode == PinDialogMode.CHANGE) {
                    OutlinedTextField(
                        value = newPin,
                        onValueChange = { newPin = filterDigits(it); error = null },
                        label = { Text(stringResource(R.string.settings_privacy_pin_new_label)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = numericKeyboard,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                    OutlinedTextField(
                        value = confirmPin,
                        onValueChange = { confirmPin = filterDigits(it); error = null },
                        label = { Text(stringResource(R.string.settings_privacy_pin_confirm_label)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = numericKeyboard,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                error?.let { msg ->
                    Text(
                        text = msg,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(currentPin, newPin, confirmPin) { error = it } }) {
                Text(stringResource(R.string.common_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}
