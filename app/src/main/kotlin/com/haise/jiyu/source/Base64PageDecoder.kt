package com.haise.jiyu.source

import android.util.Log
import com.haise.jiyu.util.rethrowIfControl
import java.io.IOException
import java.util.Base64

/**
 * Dekóduje base64 položky čtečky bez tichého vymizení celé kapitoly.
 *
 * Jednotlivá rozbitá položka se zaloguje a přeskočí (stejně jako doposud), ale když
 * selže většina nebo všechny položky, je payload strukturálně rozbitý - vrátit menší
 * nebo prázdný seznam by znamenalo tiše zahodit stránky. Místo toho surfaceujeme IOException,
 * aby UI ukázalo retry a ErrorReporter dostal skutečnou příčinu.
 */
internal fun decodeBase64PageUrls(
    encodedValues: List<String>,
    sourceLabel: String,
    resolveDecodedUrl: (String) -> String?,
): List<String> {
    var dropped = 0
    val decoded = encodedValues.mapIndexedNotNull { index, encoded ->
        val raw = try {
            String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
        } catch (e: Exception) {
            e.rethrowIfControl()
            null
        }
        val resolved = raw?.let(resolveDecodedUrl)
        if (resolved == null) {
            dropped++
            Log.w(TAG, "$sourceLabel: zahazuji nedekódovatelnou base64 stránku ${index + 1}/${encodedValues.size}")
            null
        } else {
            resolved
        }
    }

    val total = encodedValues.size
    if (total > 0 && (dropped == total || dropped * 2 > total)) {
        throw IOException("$sourceLabel: nepodařilo se dekódovat $dropped z $total base64 stránek kapitoly")
    }
    return decoded
}

private const val TAG = "Base64PageDecoder"
