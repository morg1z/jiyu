package com.haise.jiyu.ui.theme

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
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
    fun toggleGlassStyle() = viewModelScope.launch {
        settings.setGlassStyle(!settings.glassStyle.first())
    }
}

/**
 * Tužka v hlavičce stránek — jedním klepnutím přepíná styl aplikace (skleněný ↔ původní).
 * Musí být přítomná v obou variantách vzhledu, jinak by nešlo přepnout zpět.
 */
@Composable
internal fun StyleTogglePencil(
    modifier: Modifier = Modifier,
    tint: Color = LibraryGlass.secondary,
    viewModel: StyleToggleViewModel = hiltViewModel(),
) {
    IconButton(onClick = { viewModel.toggleGlassStyle() }, modifier = modifier) {
        Icon(
            TablerIcons.Pencil,
            stringResource(R.string.app_style_toggle),
            Modifier.size(23.dp),
            tint,
        )
    }
}
