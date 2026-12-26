package com.haise.jiyu.backup

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream

/**
 * Výjimka vyhozená při překročení bajtového stropu zálohy (audit DATA-05 + SEC-06).
 * Platí i tehdy, když SAF provider vrátí neznámou (`-1`) nebo podhodnocenou velikost.
 */
internal class BackupFileTooLargeException(val maxBytes: Long) :
    IllegalArgumentException(
        "Soubor zálohy je příliš velký (limit ${maxOf(1L, maxBytes / (1024L * 1024L))} MB).",
    )

/**
 * Obalí vstupní proud pevným bajtovým stropem [maxBytes]. Jakmile celkový počet přečtených
 * bajtů překročí limit, okamžitě vyhodí [BackupFileTooLargeException] ještě před neomezenou
 * alokací v paměti.
 */
internal fun boundedBackupInputStream(input: InputStream, maxBytes: Long): InputStream {
    require(maxBytes >= 0L)
    return object : FilterInputStream(input) {
        private var readTotal = 0L

        override fun read(): Int {
            val b = super.read()
            if (b != -1) account(1L)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) account(n.toLong())
            return n
        }

        override fun skip(n: Long): Long {
            val skipped = super.skip(n)
            if (skipped > 0) account(skipped)
            return skipped
        }

        private fun account(bytes: Long) {
            readTotal += bytes
            if (readTotal > maxBytes) throw BackupFileTooLargeException(maxBytes)
        }
    }
}

/** Přečte UTF-8 proud nejvýš do [maxBytes] bajtů; při překročení vyhodí [BackupFileTooLargeException]. */
internal fun readUtf8Bounded(input: InputStream, maxBytes: Long): String {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(DEFAULT_BUFFER_SIZE)
    boundedBackupInputStream(input, maxBytes).use { bounded ->
        while (true) {
            val n = bounded.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
    }
    return out.toString(Charsets.UTF_8.name())
}

/**
 * Načte z [JsonReader] JEDINÝ JSON objekt do lokálního [JSONObject] (typicky pár stovek bajtů
 * za jeden záznam kapitoly/mangy), aniž by celý soubor kdy ležel v paměti jako řetězec nebo
 * jeden obří DOM strom (audit DATA-05).
 */
internal fun JsonReader.readSingleJsonObject(): JSONObject {
    val obj = JSONObject()
    beginObject()
    while (hasNext()) {
        val key = nextName()
        when (peek()) {
            JsonToken.NULL -> nextNull()
            JsonToken.BOOLEAN -> obj.put(key, nextBoolean())
            JsonToken.STRING -> obj.put(key, nextString())
            JsonToken.NUMBER -> obj.put(key, readJsonNumber())
            JsonToken.BEGIN_OBJECT -> obj.put(key, readSingleJsonObject())
            JsonToken.BEGIN_ARRAY -> obj.put(key, readSingleJsonArray())
            else -> skipValue()
        }
    }
    endObject()
    return obj
}

internal fun JsonReader.readSingleJsonArray(): JSONArray {
    val arr = JSONArray()
    beginArray()
    while (hasNext()) {
        when (peek()) {
            JsonToken.NULL -> {
                nextNull()
                arr.put(JSONObject.NULL)
            }
            JsonToken.BOOLEAN -> arr.put(nextBoolean())
            JsonToken.STRING -> arr.put(nextString())
            JsonToken.NUMBER -> arr.put(readJsonNumber())
            JsonToken.BEGIN_OBJECT -> arr.put(readSingleJsonObject())
            JsonToken.BEGIN_ARRAY -> arr.put(readSingleJsonArray())
            else -> skipValue()
        }
    }
    endArray()
    return arr
}

private fun JsonReader.readJsonNumber(): Number {
    val raw = nextString()
    raw.toLongOrNull()?.let { return it }
    return raw.toDouble()
}
