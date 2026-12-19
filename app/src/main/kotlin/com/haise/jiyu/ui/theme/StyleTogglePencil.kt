package com.haise.jiyu.ui.theme

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import android.content.ContextWrapper
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.ui.platform.LocalContext
import dagger.hilt.internal.GeneratedComponent
import dagger.hilt.internal.GeneratedComponentManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.R
import com.haise.jiyu.settings.SettingsRepository
import compose.icons.TablerIcons
import compose.icons.tablericons.Pencil
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class StyleToggleViewModel @Inject constructor(
    private val settings: SettingsRepository,
) : ViewModel() {
    /**
     * Zapíše per-page přepis stylu. [currentlyGlass] je aktuální efektivní styl
     * stránky, na které tužka visí - čte se z globálního `useGlassStyle`, který
     * je na aktivní stránce vždy roven jejímu efektivnímu stylu (MainActivity
     * aplikuje effective = override ?: global).
     */
    fun togglePageStyle(page: String, currentlyGlass: Boolean) = viewModelScope.launch {
        settings.setGlassPageOverride(page, !currentlyGlass)
    }
}

/**
 * Tužka v hlavičce stránek — jedním klepnutím přepíná styl TÉHLE stránky (skleněný ↔ původní),
 * nezávisle na globálním výchozím ve Vzhledu (který přepisy při změně ruší).
 * Musí být přítomná v obou variantách vzhledu, jinak by nešlo přepnout zpět.
 */
@Composable
internal fun StyleTogglePencil(
    page: String,
    modifier: Modifier = Modifier,
    tint: Color = LibraryGlass.secondary,
) {
    // hiltViewModel() vyzaduje hostitelskou aktivitu s hilt grafem. V compose UI
    // testech (plain ComponentActivity) ani v previews zadny neni a samotne volani
    // by vybuchlo - tuzka se tam vykresli inertne, prepinani stylu testuji jine vrstvy.
    // Detekce jde pres retez ContextWrapperu presne jako hilt - v produkci
    // (NavBackStackEntry owner) je owner entry, ne aktivita, takze owner samotny nestaci.
    val context = LocalContext.current
    val hiltReady = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .any { it is GeneratedComponentManager<*> || it is GeneratedComponent }
    }
    if (!hiltReady) {
        IconButton(onClick = {}, modifier = modifier) {
            Icon(
                TablerIcons.Pencil,
                stringResource(R.string.app_style_toggle),
                Modifier.size(23.dp),
                tint,
            )
        }
        return
    }
    val viewModel: StyleToggleViewModel = hiltViewModel()
    IconButton(onClick = { viewModel.togglePageStyle(page, useGlassStyle) }, modifier = modifier) {
        Icon(
            TablerIcons.Pencil,
            stringResource(R.string.app_style_toggle),
            Modifier.size(23.dp),
            tint,
        )
    }
}
