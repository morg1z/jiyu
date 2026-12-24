package com.haise.jiyu.ui.theme

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Centralni mereni vysky bottom docku (audit uzivatele 2026-12, bod 9):
 * posledni polozky scrollovacich seznamu zustavaly schovane za dokem, protoze
 * kazda obrazovka kopirovala hardcoded `96.dp + navBottom` content padding -
 * magicka konstanta, ktera nesedi ani na jednu ze dvou variant docku
 * (glass plovouci pilulka vs classic NavigationBar maji ruzne vysky a obe se
 * meni s systemovymi insets / kompaktnim rezimem / font scalem).
 *
 * MainScreen zmeri skutecny overlay docku (onGloballyPositioned) a vysku
 * publikuje pres [LocalDockClearance] jako vzdalenost od spodni hrany obrazovky
 * k horni hrane docku - tedy presne prostor, ktery obsah potrebuje, aby se
 * posledni polozka vyscrollovala cela nad dok. Na obrazovkach bez docku
 * (reader, detail zdroje, ...) je hodnota 0 a [dockContentBottomPadding]
 * pada zpet na cisty nav inset + mala mezera.
 */
val LocalDockClearance = compositionLocalOf { 0.dp }

/**
 * Spodni content padding pro scrollovaci kontejnery hlavnich obrazovek.
 * Za dokem zustava videt obsah (overlay efekt je zadany), ale posledni polozka
 * se musi dat vyscrollovat cela nad nej - proto clearance + citelna mezera.
 * Zadne dvoje zapocitani nav insetu: clearance uz je merena vuci spodni hrane
 * displeje, takze navBottom se nepricita.
 */
@Composable
fun dockContentBottomPadding(gap: Dp = 12.dp): Dp {
    val clearance = LocalDockClearance.current
    return if (clearance > 0.dp) {
        clearance + gap
    } else {
        // Bez docku (nebo prvni snimek pred merenim): jen systemova zona.
        WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + gap
    }
}
