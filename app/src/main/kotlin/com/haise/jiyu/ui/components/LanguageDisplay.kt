package com.haise.jiyu.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.haise.jiyu.source.LanguageMap

@Composable
fun localizedLanguageName(name: String): String =
    LanguageMap.labelResId(name)?.let { stringResource(it) } ?: name
