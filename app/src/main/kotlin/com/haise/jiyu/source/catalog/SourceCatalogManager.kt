package com.haise.jiyu.source.catalog

import android.content.Context
import com.haise.jiyu.util.report
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SourceCatalogManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val loadResult: Result<List<CatalogSource>> by lazy {
        loadFromProvider {
            context.assets.open("source_catalog.json").bufferedReader().use { it.readText() }
        }
    }

    val catalog: List<CatalogSource>
        get() = loadResult.getOrDefault(emptyList())

    /** Chyba načtení/parsování `source_catalog.json`, pokud selhalo (SRC-08 — nesmí se tiše zahodit). */
    val loadError: Throwable?
        get() = loadResult.exceptionOrNull()

    internal companion object {
        internal fun loadFromProvider(readJson: () -> String): Result<List<CatalogSource>> =
            runCatching { CatalogSource.listFromJson(readJson()) }
                .onFailure { it.report("source:catalog:load") }
    }
}
