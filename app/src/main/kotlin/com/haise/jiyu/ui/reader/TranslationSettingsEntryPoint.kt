package com.haise.jiyu.ui.reader

import com.haise.jiyu.settings.SettingsRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Přístup k [SettingsRepository] přímo z `BubbleOverlayLayer` (režimy SFX a art-textu,
 * JIYU-94) — stejný důvod a vzor jako [TextPatchEntryPoint] a [CustomFontEntryPoint]:
 * `BubbleOverlayLayer` volají různé čtečky (`ReaderPager`, `MangaPageCurlReader`,
 * `WebtoonReader`) bez společného ViewModelu, takže živý tok nastavení drží všechny
 * čtečky synchronizované bez protahování parametrů přes celý strom composables.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface TranslationSettingsEntryPoint {
    fun settingsRepository(): SettingsRepository
}
