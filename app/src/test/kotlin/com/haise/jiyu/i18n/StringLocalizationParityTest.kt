package com.haise.jiyu.i18n

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * UI-L3: hlídá, že žádný ze podporovaných jazyků (`values-en`, `values-es`, `values-fr`)
 * neztrácí řetězce přítomné ve výchozím `values/strings.xml` (jinak by se španělskému nebo
 * francouzskému čtenáři zobrazila česká hláška).
 */
class StringLocalizationParityTest {

    private fun resDir(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("res directory not found from cwd=${File(".").absolutePath}")
    }

    private fun resourceKeys(stringsXml: File): Set<String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stringsXml)
        val root = doc.documentElement
        val keys = linkedSetOf<String>()
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i) as? Element ?: continue
            if (node.tagName == "string" || node.tagName == "plurals") {
                if (node.getAttribute("translatable") == "false") continue
                val name = node.getAttribute("name")
                if (name.isNotBlank()) keys.add(name)
            }
        }
        return keys
    }

    @Test
    fun `en, es, and fr string resources contain every translatable key from default strings`() {
        val baseDir = resDir()
        val defaultKeys = resourceKeys(File(baseDir, "values/strings.xml"))
        assertTrue(defaultKeys.isNotEmpty())

        for (localeDir in listOf("values-en", "values-es", "values-fr")) {
            val localeKeys = resourceKeys(File(baseDir, "$localeDir/strings.xml"))
            val missing = (defaultKeys - localeKeys).sorted()
            assertTrue(
                "$localeDir/strings.xml is missing ${missing.size} key(s): ${missing.take(15)}",
                missing.isEmpty(),
            )
        }
    }
}
