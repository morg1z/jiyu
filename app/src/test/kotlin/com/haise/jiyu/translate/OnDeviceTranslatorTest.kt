package com.haise.jiyu.translate

import com.google.mlkit.nl.translate.TranslateLanguage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDeviceTranslatorTest {

    @Test
    fun `looksLikeUnpivotedEnglish flags English leak into Czech`() {
        assertTrue(
            OnDeviceTranslator.looksLikeUnpivotedEnglish(
                "THERE'S A LOT OF FUN HERE! PLEASE WARM UP ON YOUR WAY HOME.",
                TranslateLanguage.CZECH,
            ),
        )
        assertTrue(
            OnDeviceTranslator.looksLikeUnpivotedEnglish(
                "I went to visit Masaharu to see him happy.",
                TranslateLanguage.CZECH,
            ),
        )
    }

    @Test
    fun `looksLikeUnpivotedEnglish ignores Czech and Japanese outputs`() {
        assertFalse(
            OnDeviceTranslator.looksLikeUnpivotedEnglish(
                "DĚKUJI, LU-KUN.",
                TranslateLanguage.CZECH,
            ),
        )
        assertFalse(
            OnDeviceTranslator.looksLikeUnpivotedEnglish(
                "トシキ、今日は来てくれてありがとうな。",
                TranslateLanguage.CZECH,
            ),
        )
        assertFalse(
            OnDeviceTranslator.looksLikeUnpivotedEnglish(
                "OK!",
                TranslateLanguage.CZECH,
            ),
        )
    }
}
