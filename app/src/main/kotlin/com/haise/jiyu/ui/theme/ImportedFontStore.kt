package com.haise.jiyu.ui.theme

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Metadata jednoho importovaného fontu (JIYU-122).
 */
data class ImportedFontMeta(
    /** Stabilní identita = krátký hash obsahu - stejný soubor importovaný dvakrát je tentýž font. */
    val id: String,
    val displayName: String,
    val fileName: String,
    val sizeBytes: Long,
) {
    /** Klíč používaný ve fontových preferencích (ui_font/novel_font/heading_font). */
    val key: String get() = "imported:$id"
}

/**
 * Import uživatelských TTF/OTF přes Storage Access Framework (JIYU-122).
 *
 * Bezpečnostní invarianty (sdílené duchovně s [CustomFontRepository], ale NESMÍŠENÉ -
 * bublinové fonty z URL a UI fonty ze SAF jsou oddělené světy s odděleným úložištěm):
 * - velikostní strop [MAX_IMPORT_BYTES] vynucený STREAMOVANĚ (ne jen deklarovanou délkou),
 * - magic bytes validace sfnt rodiny (TTF/OTF/TTC) - HTML stránku nebo obrázek přejmenovaný
 *   na .ttf odmítneme dřív, než se cokoliv uloží,
 * - atomický zápis přes tmp+rename - půlka fontu po pádu nikdy nevznikne,
 * - soubory žijí v app-private úložišti, SAF trvalého oprávnění nepotřebujeme (kopie).
 *
 * Font je validován i strukturou: hlavička sfnt musí mít konzistentní tabulkový adresář
 * a 'name' tabulku se pokoušíme reálně naparsovat pro zobrazované jméno. Fonty, které
 * projdou magic bytes ale mají rozbitou strukturu, import končí chybou.
 */
@Singleton
class ImportedFontStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settings: com.haise.jiyu.settings.SettingsRepository,
) {
    val fontsDir: File
        get() = File(context.filesDir, IMPORT_DIR).apply { if (!exists()) mkdirs() }

    /** Aktuální seznam importovaných fontů - zdroj pravdy je metadata preference,
     *  ale osiřelé záznamy bez souboru se při čtení filtrují (uživatel mohl data
     *  appky smazat nebo restore přenést jen nastavení bez souborů). */
    val importedFonts: Flow<List<ImportedFontMeta>> = kotlinx.coroutines.flow.flow {
        emit(loadValid())
    }

    suspend fun loadValid(): List<ImportedFontMeta> = withContext(Dispatchers.IO) {
        parseMetadata(settings.importedFontsJson.first())
            .filter { File(fontsDir, it.fileName).exists() }
    }

    /**
     * Importuje font z SAF [uri]. Výsledek je metadata nebo popis chyby pro uživatele.
     * Duplicitní obsah (stejný hash) je no-op success - vrací existující záznam.
     */
    suspend fun import(uri: Uri): Result<ImportedFontMeta> = withContext(Dispatchers.IO) {
        val tmpFile = File(fontsDir, "import.tmp")
        try {
            val written = streamWithCap(uri, tmpFile)
                ?: return@withContext Result.failure(IOException("font je větší než $MAX_IMPORT_MB MB nebo se nepodařilo otevřít"))
            if (written == 0L) {
                tmpFile.delete()
                return@withContext Result.failure(IOException("prázdný soubor"))
            }
            val bytes = tmpFile.readBytes()
            val validation = validateFontStructure(bytes)
            if (validation != null) {
                tmpFile.delete()
                return@withContext Result.failure(IOException(validation))
            }
            val id = contentHash(bytes)
            val existing = parseMetadata(settings.importedFontsJson.first()).firstOrNull { it.id == id }
            if (existing != null && File(fontsDir, existing.fileName).exists()) {
                tmpFile.delete()
                return@withContext Result.success(existing)
            }
            val displayName = parseFontFamilyName(bytes)
                ?: uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.')
                ?: "Vlastní font"
            val fileName = "imported_$id.ttf"
            val finalFile = File(fontsDir, fileName)
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
            val meta = ImportedFontMeta(id, displayName, fileName, written)
            val updated = parseMetadata(settings.importedFontsJson.first())
                .filter { it.id != id } + meta
            settings.setImportedFontsJson(serializeMetadata(updated))
            Result.success(meta)
        } catch (e: Exception) {
            tmpFile.delete()
            Result.failure(e)
        }
    }

    /** Odebere importovaný font - soubor i metadata. Fontové preference, které na něj
     *  ukazují, při čtení spadnou na výchozí (řeší UiFont resolution vrstva). */
    suspend fun delete(id: String): Unit = withContext(Dispatchers.IO) {
        val updated = parseMetadata(settings.importedFontsJson.first()).filter { it.id != id }
        settings.setImportedFontsJson(serializeMetadata(updated))
        File(fontsDir, "imported_$id.ttf").delete()
    }

    /** Soubor fontu pro runtime načtení - null když neexistuje. */
    fun fileFor(id: String): File? =
        File(fontsDir, "imported_$id.ttf").takeIf { it.exists() }

    // ── Interní implementace ────────────────────────────────────────────────

    /** Streamuje SAF obsah do souboru s vynuceným stropem - null když cap překročen
     *  nebo stream nejde otevřít. Vrací počet zapsaných bytů. */
    private fun streamWithCap(uri: Uri, target: File): Long? {
        val input = context.contentResolver.openInputStream(uri) ?: return null
        var written = 0L
        input.use { ins ->
            target.outputStream().use { out ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val read = ins.read(buffer)
                    if (read == -1) break
                    written += read
                    if (written > MAX_IMPORT_BYTES) {
                        target.delete()
                        return null
                    }
                    out.write(buffer, 0, read)
                }
            }
        }
        return written
    }

    companion object {
        const val IMPORT_DIR = "imported_ui_fonts"
        // stejný strop jako bublinové fonty (10 MB) - komfortní i pro CJK variable fonty.
        // (hodnota zduplikovana - companion CustomFontRepository je private, a nesmisenost
        // svetu je explicitni pozadavek specu, takze zadne sdileni pres public api)
        const val MAX_IMPORT_BYTES = 10L * 1024 * 1024
        const val MAX_IMPORT_MB = MAX_IMPORT_BYTES / 1024 / 1024

        /** Krátký stabilní hash obsahu pro identitu fontu. */
        fun contentHash(bytes: ByteArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        /**
         * Validace struktury sfnt - null = platný font, jinak popis chyby.
         * Čistá funkce pro testovatelnost.
         */
        fun validateFontStructure(bytes: ByteArray): String? {
            if (bytes.size < 12) return "soubor je moc malý na font"
            val magic = bytes.copyOfRange(0, 4)
            val isSfnt = magic.contentEquals(byteArrayOf(0, 1, 0, 0)) || // TrueType
                magic.contentEquals(byteArrayOf('O'.code.toByte(), 'T'.code.toByte(), 'T'.code.toByte(), 'O'.code.toByte())) || // CFF/OpenType
                magic.contentEquals(byteArrayOf('t'.code.toByte(), 'r'.code.toByte(), 'u'.code.toByte(), 'e'.code.toByte())) || // starý Mac TrueType
                magic.contentEquals(byteArrayOf('t'.code.toByte(), 't'.code.toByte(), 'c'.code.toByte(), 'f'.code.toByte())) // kolekce
            if (!isSfnt) return "není to TTF/OTF font (chybí sfnt hlavička)"
            if (magic.contentEquals(byteArrayOf('t'.code.toByte(), 't'.code.toByte(), 'c'.code.toByte(), 'f'.code.toByte()))) {
                return "kolekce .ttc zatím není podporovaná - importuj jednotlivý .ttf/.otf"
            }
            // tabulkový adresář: numTables na offsetu 4, záznamy po 16 bytech od offsetu 12
            val numTables = readUInt16(bytes, 4)
            if (numTables < 4 || numTables > 200) return "rozbitá struktura fontu (numTables=$numTables)"
            val dirEnd = 12 + numTables * 16
            if (bytes.size < dirEnd) return "useknutý tabulkový adresář"
            var hasName = false
            for (i in 0 until numTables) {
                val off = 12 + i * 16
                val tag = String(bytes.copyOfRange(off, off + 4), Charsets.US_ASCII)
                val tableOffset = readUInt32(bytes, off + 8)
                val tableLength = readUInt32(bytes, off + 12)
                if (tableOffset + tableLength > bytes.size) {
                    return "tabulka $tag přesahuje konec souboru"
                }
                if (tag == "name") hasName = true
            }
            if (!hasName) return "font nemá 'name' tabulku"
            return null
        }

        /**
         * Vyparsuje family jméno z 'name' tabulky - prioritně Preferred Family (16),
         * pak Family (1), pak Full Name (4). Windows záznamy jsou UTF-16BE, Mac latin.
         * Čistá funkce pro testovatelnost; null když se jméno nedá zjistit.
         */
        fun parseFontFamilyName(bytes: ByteArray): String? {
            if (validateFontStructure(bytes) != null) return null
            val numTables = readUInt16(bytes, 4)
            var nameOffset = -1
            var nameLength = -1
            for (i in 0 until numTables) {
                val off = 12 + i * 16
                val tag = String(bytes.copyOfRange(off, off + 4), Charsets.US_ASCII)
                if (tag == "name") {
                    nameOffset = readUInt32(bytes, off + 8)
                    nameLength = readUInt32(bytes, off + 12)
                    break
                }
            }
            if (nameOffset < 0 || nameOffset + 6 > bytes.size) return null
            val count = readUInt16(bytes, nameOffset + 2)
            val stringOffset = readUInt16(bytes, nameOffset + 4)
            // záznamy: platformID, encodingID, languageID, nameID, length, offset (po 12 bytech)
            data class Rec(val platform: Int, val nameId: Int, val lang: Int, val length: Int, val offset: Int)
            val records = mutableListOf<Rec>()
            for (i in 0 until count) {
                val ro = nameOffset + 6 + i * 12
                if (ro + 12 > bytes.size) break
                records += Rec(
                    platform = readUInt16(bytes, ro),
                    nameId = readUInt16(bytes, ro + 6),
                    lang = readUInt16(bytes, ro + 4),
                    length = readUInt16(bytes, ro + 8),
                    offset = readUInt16(bytes, ro + 10),
                )
            }
            fun decode(rec: Rec): String? {
                val start = nameOffset + stringOffset + rec.offset
                if (start + rec.length > bytes.size) return null
                val raw = bytes.copyOfRange(start, start + rec.length)
                return try {
                    when (rec.platform) {
                        // Windows a Unicode platformy jedou UTF-16BE
                        0, 3 -> String(raw, Charsets.UTF_16BE).trim()
                        else -> String(raw, Charsets.ISO_8859_1).trim()
                    }.ifBlank { null }
                } catch (e: Exception) {
                    null
                }
            }
            // priorita: Preferred Family (16) windows/anglicky -> Family (1) -> Full (4)
            for (nameId in listOf(16, 1, 4)) {
                val candidates = records.filter { it.nameId == nameId }
                    .sortedByDescending { if (it.platform == 3) 1 else 0 }
                for (rec in candidates) {
                    decode(rec)?.let { return it }
                }
            }
            return null
        }

        private fun readUInt16(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

        private fun readUInt32(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)

        fun parseMetadata(json: String): List<ImportedFontMeta> {
            if (json.isBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                (0 until arr.length()).mapNotNull { i ->
                    val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                    ImportedFontMeta(
                        id = obj.optString("id"),
                        displayName = obj.optString("name"),
                        fileName = obj.optString("file"),
                        sizeBytes = obj.optLong("size"),
                    ).takeIf { it.id.isNotBlank() && it.fileName.isNotBlank() }
                }
            } catch (e: Exception) {
                emptyList()
            }
        }

        fun serializeMetadata(list: List<ImportedFontMeta>): String {
            val arr = JSONArray()
            for (meta in list) {
                arr.put(JSONObject().apply {
                    put("id", meta.id)
                    put("name", meta.displayName)
                    put("file", meta.fileName)
                    put("size", meta.sizeBytes)
                })
            }
            return arr.toString()
        }
    }
}
