package com.haise.jiyu.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.haise.jiyu.R

/**
 * DNS-over-HTTPS přepínač (výchozí ZAPNUTO) - viz `DnsOverHttpsConfig`/`ToggleableDns`
 * v AppModule: zapnuto jede resolving přes Cloudflare DoH (pomáhá, když ISP/router DNS
 * zdroje blokuje), vypnuto přes systémové DNS. Přepínač platí okamžitě, bez restartu.
 */
@Composable
fun DnsOverHttpsSection(viewModel: SettingsViewModel, embedded: Boolean = false) {
    val enabled by viewModel.dnsOverHttpsEnabled.collectAsStateWithLifecycle()
    val row: @Composable () -> Unit = {
        SettingsToggleRow(
            title = stringResource(R.string.settings_doh_title),
            description = stringResource(R.string.settings_doh_desc),
            checked = enabled,
            onCheckedChange = { viewModel.setDnsOverHttpsEnabled(it) },
        )
    }
    if (embedded) {
        row()
    } else {
        SettingsSection(title = stringResource(R.string.settings_doh_section_title)) {
            row()
        }
    }
}
