package com.haise.jiyu.ui.reader

import com.haise.jiyu.util.PageImageSource
import com.haise.jiyu.util.PageSlicer
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Přístup k [PageSlicer] a [PageImageSource] přímo z composable - stejný vzor jako
 * [TextPatchEntryPoint]: `WebtoonPage` ani `MangaGroupContent` žádný ViewModel nedostávají.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface PageSliceEntryPoint {
    fun pageSlicer(): PageSlicer
    fun pageImageSource(): PageImageSource
}
