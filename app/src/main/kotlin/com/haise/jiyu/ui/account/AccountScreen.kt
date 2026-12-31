package com.haise.jiyu.ui.account

import com.haise.jiyu.ui.components.JiyuLoadingIndicator


import com.haise.jiyu.ui.theme.dockContentBottomPadding
import compose.icons.TablerIcons
import compose.icons.tablericons.*


import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import com.haise.jiyu.R
import com.haise.jiyu.auth.JiyuUser
import com.haise.jiyu.ui.theme.Cyan
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.glassGradient
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.ui.theme.screenTitleStyle

@Composable
fun AccountScreen(
    onBack: () -> Unit,
    viewModel: AccountViewModel = hiltViewModel(),
) {
    val currentUser           by viewModel.currentUser.collectAsStateWithLifecycle()
    val authState             by viewModel.authState.collectAsStateWithLifecycle()
    val syncState             by viewModel.syncState.collectAsStateWithLifecycle()
    val ownerConflict         by viewModel.ownerConflict.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHost = remember { SnackbarHostState() }
    val errorPrefix = stringResource(R.string.account_error_prefix)
    val confirmEmailText = stringResource(R.string.account_confirm_email_sent)
    val passwordResetSentText = stringResource(R.string.account_password_reset_sent)

    LaunchedEffect(authState) {
        when (val s = authState) {
            is AuthUiState.Error -> {
                snackbarHost.showSnackbar(errorPrefix.format(s.message))
                viewModel.clearAuthState()
            }
            is AuthUiState.Success -> viewModel.clearAuthState()
            is AuthUiState.ConfirmEmail -> {
                snackbarHost.showSnackbar(confirmEmailText, duration = SnackbarDuration.Long)
                viewModel.clearAuthState()
            }
            is AuthUiState.Done -> {
                snackbarHost.showSnackbar(passwordResetSentText)
                viewModel.clearAuthState()
            }
            else -> Unit
        }
    }

    LaunchedEffect(syncState) {
        when (val s = syncState) {
            is SyncState.Done -> { snackbarHost.showSnackbar(s.message); viewModel.clearSyncState() }
            is SyncState.Error -> { snackbarHost.showSnackbar(errorPrefix.format(s.message)); viewModel.clearSyncState() }
            else -> Unit
        }
    }

    if (ownerConflict) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { viewModel.dismissOwnerConflict() },
            title = { Text(stringResource(R.string.account_owner_conflict_title)) },
            text = { Text(stringResource(R.string.account_owner_conflict_message)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { viewModel.resolveOwnerConflictUseCloud() }) {
                    Text(stringResource(R.string.account_owner_conflict_use_cloud))
                }
            },
            dismissButton = {
                Row {
                    androidx.compose.material3.TextButton(onClick = { viewModel.dismissOwnerConflict() }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                    androidx.compose.material3.TextButton(onClick = { viewModel.resolveOwnerConflictKeepLocal() }) {
                        Text(stringResource(R.string.account_owner_conflict_keep_local))
                    }
                }
            },
        )
    }

    Box(modifier = Modifier.fillMaxSize().screenCanvas()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .padding(horizontal = 16.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp).offset(x = (-12).dp),
            ) {
                IconButton(onClick = onBack) {
                    Icon(TablerIcons.ArrowBack, contentDescription = stringResource(R.string.common_back), tint = TextSecondary)
                }
                Text(
                    text = stringResource(R.string.account_title),
                    style = screenTitleStyle(fontSize = 22.sp, letterSpacing = 1.sp),
                )
            }

            val user = currentUser
            if (user == null) {
                SignedOutContent(
                    isLoading = authState is AuthUiState.Loading,
                    onSignInGoogle = { viewModel.signInWithGoogle(context) },
                )
            } else {
                SignedInContent(
                    user = user,
                    isSyncing = syncState is SyncState.Syncing,
                    onSync = { viewModel.syncNow() },
                    onSignOut = { viewModel.signOut() },
                )
            }

            Spacer(Modifier.height(dockContentBottomPadding(16.dp)))
        }

        SnackbarHost(
            hostState = snackbarHost,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = dockContentBottomPadding(8.dp)),
        )
    }
}

@Composable
private fun SignedOutContent(
    isLoading: Boolean,
    onSignInGoogle: () -> Unit,
) {

    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            imageVector = TablerIcons.User,
            contentDescription = null,
            tint = Violet.copy(alpha = 0.5f),
            modifier = Modifier.size(80.dp),
        )
        Text(
            stringResource(R.string.account_cloud_title),
            style = screenTitleStyle(fontSize = 26.sp),
        )
        Text(
            stringResource(R.string.account_sync_subtitle),
            color = TextSecondary, fontSize = 13.sp, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))

        // E-mailové přihlašování skončilo (2026-12-25): potvrzovací e-maily nešlo bez
        // placené služby nebo vlastní domény spolehlivě doručit. Zůstává jen Google.
        if (isLoading) {
            JiyuLoadingIndicator(size = 48.dp)
        } else {
            Button(
                onClick = onSignInGoogle,
                colors = ButtonDefaults.buttonColors(containerColor = Violet),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(0.82f).height(52.dp),
            ) {
                Text(stringResource(R.string.account_signin_google), color = Color.White, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun SignedInContent(
    user: JiyuUser,
    isSyncing: Boolean,
    onSync: () -> Unit,
    onSignOut: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (user.avatarUrl != null) {
            AsyncImage(
                model = user.avatarUrl,
                contentDescription = stringResource(R.string.account_avatar_desc_named, user.displayName ?: ""),
                modifier = Modifier.size(80.dp).clip(CircleShape),
            )
        } else {
            Icon(
                TablerIcons.User,
                contentDescription = stringResource(R.string.account_avatar_desc),
                tint = Violet,
                modifier = Modifier.size(80.dp),
            )
        }
        Text(user.displayName ?: stringResource(R.string.account_default_username), color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        if (user.email != null) {
            Text(user.email, color = TextSecondary, fontSize = 13.sp)
        }
        Spacer(Modifier.height(8.dp))

        // Cloud sync karta
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(glassGradient)
                .padding(20.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(TablerIcons.CloudUpload, contentDescription = null, tint = Cyan, modifier = Modifier.size(22.dp))
                    Text(
                        "  " + stringResource(R.string.account_cloud_sync_title),
                        color = TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                    )
                }
                Text(
                    stringResource(R.string.account_cloud_sync_desc),
                    color = TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
                Button(
                    onClick = onSync,
                    enabled = !isSyncing,
                    colors = ButtonDefaults.buttonColors(containerColor = Cyan.copy(alpha = 0.2f)),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (isSyncing) {
                        JiyuLoadingIndicator(size = 18.dp, strokeWidth = 2.dp)
                        Text("  " + stringResource(R.string.account_syncing), color = Cyan)
                    } else {
                        Icon(TablerIcons.CloudUpload, contentDescription = null, tint = Cyan, modifier = Modifier.size(18.dp))
                        Text("  " + stringResource(R.string.account_sync_now), color = Cyan, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        TextButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth()) {
            Icon(TablerIcons.Logout, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(18.dp))
            Text("  " + stringResource(R.string.account_sign_out), color = TextSecondary)
        }
    }
}
