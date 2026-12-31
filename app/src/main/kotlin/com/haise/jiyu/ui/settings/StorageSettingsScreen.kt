package com.haise.jiyu.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.haise.jiyu.R
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.screenCanvas
import compose.icons.TablerIcons
import compose.icons.tablericons.Trash

// Coil `diskCache` je pořád označený jako experimentální API - používáme ho vědomě
// (jinak nejde zjistit ani vyprázdnit velikost obrázkové cache), opt-in je tu proto,
// aby to byl vědomý záměr, ne přehlédnutý warning.
@OptIn(coil.annotation.ExperimentalCoilApi::class)
@Composable
fun StorageSettingsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val cacheCount by viewModel.cacheCount.collectAsStateWithLifecycle()
    val imageProxyEnabled by viewModel.imageProxyEnabled.collectAsStateWithLifecycle()
    val dnsOverHttpsEnabled by viewModel.dnsOverHttpsEnabled.collectAsStateWithLifecycle()
    val proxy by viewModel.proxy.collectAsStateWithLifecycle()

    Scaffold(containerColor = Color.Transparent, contentWindowInsets = WindowInsets(0, 0, 0, 0)) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .screenCanvas()
                .padding(innerPadding),
        ) {
            SettingsSubScreenHeader(title = stringResource(R.string.settings_main_storage_title), onBack = onBack)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
            ) {
                SettingsSection(title = stringResource(R.string.settings_storage_translation_cache_title)) {
                    Text(
                        text = pluralStringResource(R.plurals.settings_storage_translation_cache_count, cacheCount, cacheCount),
                        color = TextSecondary,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    OutlinedButton(
                        onClick = { viewModel.clearTranslationCache() },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Icon(TablerIcons.Trash, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                        Text(stringResource(R.string.settings_storage_clear_cache_button))
                    }
                }

                Spacer(Modifier.height(12.dp))

                SettingsSection(title = stringResource(R.string.settings_storage_image_cache_title)) {
                    val imgContext = LocalContext.current
                    var diskCacheSize by remember { mutableStateOf(0L) }
                    LaunchedEffect(Unit) {
                        diskCacheSize = (coil.Coil.imageLoader(imgContext).diskCache?.size ?: 0L) +
                            com.haise.jiyu.source.PageGapFiller.persistentCacheBytes(imgContext)
                    }
                    val sizeStr = when {
                        diskCacheSize >= 1_048_576L -> "%.1f MB".format(diskCacheSize / 1_048_576.0)
                        diskCacheSize >= 1_024L -> "%.0f KB".format(diskCacheSize / 1_024.0)
                        else -> "$diskCacheSize B"
                    }
                    Text(
                        text = stringResource(R.string.settings_storage_disk_cache_size, sizeStr),
                        color = TextSecondary,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    OutlinedButton(
                        onClick = {
                            coil.Coil.imageLoader(imgContext).diskCache?.clear()
                            com.haise.jiyu.source.PageGapFiller.clearPersistentCache(imgContext)
                            diskCacheSize = 0L
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Icon(TablerIcons.Trash, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                        Text(stringResource(R.string.settings_storage_clear_image_cache_button))
                    }
                }

                Spacer(Modifier.height(12.dp))

                OnnxModelsStorageSection(viewModel)

                Spacer(Modifier.height(12.dp))

                ExpandableSettingsCard(
                    title = stringResource(R.string.settings_storage_network_advanced_title),
                    description = stringResource(R.string.settings_storage_network_advanced_desc),
                    initiallyExpanded = imageProxyEnabled || proxy != null || !dnsOverHttpsEnabled,
                ) {
                    ImageProxySection(viewModel, embedded = true)
                    DnsOverHttpsSection(viewModel, embedded = true)
                    NetworkProxySection(viewModel, embedded = true)
                }

                val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                Spacer(Modifier.height(dockContentBottomPadding()))
            }
        }
    }
}

@Composable
private fun OnnxModelsStorageSection(viewModel: SettingsViewModel) {
    val downloadState by viewModel.onnxDownloadState.collectAsStateWithLifecycle()
    var refreshTick by remember { mutableStateOf(0) }
    val readyCount = remember(downloadState, refreshTick) { viewModel.onnxReadyCount() }
    val totalCount = remember { viewModel.onnxTotalCount() }
    val totalBytes = remember(downloadState, refreshTick) { viewModel.onnxDownloadedBytes() }
    val sizeMb = remember(totalBytes) { "%.1f MB".format(totalBytes / 1_048_576.0) }

    SettingsSection(title = stringResource(R.string.settings_storage_onnx_models_title)) {
        Text(
            text = stringResource(R.string.settings_storage_onnx_models_status, readyCount, totalCount, sizeMb),
            color = TextSecondary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        Text(
            text = stringResource(R.string.settings_storage_onnx_models_desc),
            color = TextSecondary,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        when (val st = downloadState) {
            is com.haise.jiyu.translate.OnnxDownloadState.Downloading -> {
                val fraction = (st.downloadedBytes.toFloat() / st.totalBytes.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                val pct = (fraction * 100f).toInt()
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(
                        text = stringResource(R.string.onnx_download_banner, st.fileIndex, st.totalFiles, pct),
                        color = TextSecondary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(4.dp))
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            is com.haise.jiyu.translate.OnnxDownloadState.Error -> {
                Text(
                    text = stringResource(R.string.onnx_download_error, st.fileName),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            else -> Unit
        }
        val isDownloading = downloadState is com.haise.jiyu.translate.OnnxDownloadState.Downloading
        val allReady = readyCount >= totalCount
        OutlinedButton(
            onClick = { viewModel.downloadAllOnnxModels() },
            enabled = !isDownloading && !allReady,
            colors = ButtonDefaults.outlinedButtonColors(
                disabledContentColor = TextSecondary.copy(alpha = 0.85f),
            ),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        ) {
            Text(
                stringResource(
                    if (allReady) R.string.settings_storage_onnx_models_ready_button
                    else R.string.settings_storage_onnx_download_button,
                ),
            )
        }
        OutlinedButton(
            onClick = {
                viewModel.deleteAllOnnxModels()
                refreshTick++
            },
            enabled = !isDownloading && totalBytes > 0L,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        ) {
            Icon(TablerIcons.Trash, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
            Text(stringResource(R.string.settings_storage_onnx_delete_button))
        }
    }
}
