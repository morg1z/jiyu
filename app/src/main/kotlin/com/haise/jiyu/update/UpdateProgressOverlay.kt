package com.haise.jiyu.update

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.haise.jiyu.R
import com.haise.jiyu.ui.theme.AccentLight
import com.haise.jiyu.ui.theme.DeepSpace
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import compose.icons.TablerIcons
import compose.icons.tablericons.X

/**
 * Kompaktní neblokující banner pro stahování aktualizace - náhrada za dřívější
 * celoobrazovkový cultivation/Qi overlay (JIYU-44/45): žádný shader, žádné částice,
 * žádná nekonečná animace pozadí, žádné zablokování obsahu appky. Stav žije mimo
 * obrazovku Nastavení (viz [ApkUpdateInstaller]), vložit jednou vysoko ve stromu
 * (MainActivity). Obsah: reálný progress ze systémového DownloadManageru a stavy
 * stahování/přípravy/instalace - selhání overlay zavře (retry je v Nastavení).
 */
@Composable
fun UpdateProgressOverlay(installer: ApkUpdateInstaller) {
    val visible by installer.overlayVisible.collectAsStateWithLifecycle()
    val state by installer.downloadState.collectAsStateWithLifecycle()
    // Neresitelne selhani nema smysl drzet v teto obrazovce - schovej overlay a
    // necht uzivatele padnout zpet do Nastaveni, kde uz existuje Retry tlacitko.
    LaunchedEffect(state) {
        if (state is UpdateDownloadState.Failed) installer.dismissOverlay()
    }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInVertically(initialOffsetY = { it / 2 }),
        exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 2 }),
    ) {
        val current = state
        val label = when (current) {
            is UpdateDownloadState.Downloading ->
                if (current.progress >= 0) "Stahování aktualizace… ${current.progress} %" else "Stahování aktualizace…"
            UpdateDownloadState.ReadyToInstall -> "Ověřeno – otevírám instalaci…"
            else -> "Připravuji stahování…"
        }
        // Banner ukotvený dolů; neblokuje obsah - fillMaxSize Box bez pozadí/clickable
        // sám dotyky nepohltí (hit-testuje se jen vykreslené dítko = karta), takže obsah
        // appky pod ním zůstává interaktivní. Není tu žádný fullscreen scrim.
        Box(
            modifier = Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = DeepSpace.copy(alpha = 0.94f),
                tonalElevation = 6.dp,
                shadowElevation = 8.dp,
            ) {
                Column(
                    modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            label,
                            color = TextPrimary,
                            fontSize = 14.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(4.dp))
                        IconButton(onClick = { installer.dismissOverlay() }) {
                            Icon(
                                TablerIcons.X,
                                contentDescription = stringResource(R.string.common_close),
                                tint = TextSecondary,
                            )
                        }
                    }
                    val progress = (current as? UpdateDownloadState.Downloading)?.progress
                    if (progress != null && progress >= 0) {
                        LinearProgressIndicator(
                            progress = { progress / 100f },
                            modifier = Modifier.fillMaxWidth().padding(end = 12.dp),
                            color = AccentLight,
                            trackColor = TextSecondary.copy(alpha = 0.2f),
                        )
                    } else {
                        // Neurčitý stav (DownloadManager ještě nezná velikost / příprava /
                        // otevírání instalace) - indeterminate indikátor místo falešných procent.
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().padding(end = 12.dp),
                            color = AccentLight,
                            trackColor = TextSecondary.copy(alpha = 0.2f),
                        )
                    }
                }
            }
        }
    }
}
