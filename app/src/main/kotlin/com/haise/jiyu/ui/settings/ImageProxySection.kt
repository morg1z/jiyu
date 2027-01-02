package com.haise.jiyu.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.haise.jiyu.R

/**
 * Úsporný režim obrázků (proxy wsrv.nl) - VÝCHOZÍ VYPNUTO. Popis výslovně říká, že služba uvidí adresy
 * stahovaných obrázků, protože jde o třetí stranu (viz `ImageProxyInterceptor`).
 */
@Composable
fun ImageProxySection(viewModel: SettingsViewModel, embedded: Boolean = false) {
    val enabled by viewModel.imageProxyEnabled.collectAsStateWithLifecycle()
    val row: @Composable () -> Unit = {
        SettingsToggleRow(
            title = stringResource(R.string.settings_image_proxy_title),
            description = stringResource(R.string.settings_image_proxy_desc),
            checked = enabled,
            onCheckedChange = { viewModel.setImageProxyEnabled(it) },
        )
    }
    if (embedded) {
        row()
    } else {
        SettingsSection(title = stringResource(R.string.settings_image_proxy_section_title)) {
            row()
        }
    }
}
