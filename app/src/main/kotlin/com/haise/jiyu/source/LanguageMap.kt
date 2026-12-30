package com.haise.jiyu.source

import androidx.annotation.StringRes
import com.haise.jiyu.R

object LanguageMap {
    val displayNames = listOf(
        "Auto", "English", "Czech", "Indonesian", "Japanese", "Korean",
        "Chinese", "Chinese (Traditional)", "French", "Spanish", "Portuguese", "German", "Russian", "Polish",
    )

    @StringRes
    fun labelResId(name: String): Int? = when (name) {
        "Auto" -> R.string.lang_name_auto
        "English" -> R.string.lang_name_english
        "Czech" -> R.string.lang_name_czech
        "Slovak" -> R.string.lang_name_slovak
        "Indonesian" -> R.string.lang_name_indonesian
        "Japanese" -> R.string.lang_name_japanese
        "Korean" -> R.string.lang_name_korean
        "Chinese" -> R.string.lang_name_chinese
        "Chinese (Traditional)" -> R.string.lang_name_chinese_traditional
        "French" -> R.string.lang_name_french
        "Spanish" -> R.string.lang_name_spanish
        "Portuguese" -> R.string.lang_name_portuguese
        "German" -> R.string.lang_name_german
        "Russian" -> R.string.lang_name_russian
        "Polish" -> R.string.lang_name_polish
        else -> null
    }

    fun toMangaDexCode(name: String): String = when (name) {
        "English" -> "en"
        "Czech" -> "cs"
        "Indonesian" -> "id"
        "Japanese" -> "ja"
        "Korean" -> "ko"
        "Chinese" -> "zh"
        "Chinese (Traditional)" -> "zh-hk"
        "French" -> "fr"
        "Spanish" -> "es"
        "Portuguese" -> "pt-br"
        "German" -> "de"
        "Russian" -> "ru"
        "Polish" -> "pl"
        else -> "en"
    }
}
