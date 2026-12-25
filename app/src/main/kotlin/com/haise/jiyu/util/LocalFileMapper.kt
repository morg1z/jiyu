package com.haise.jiyu.util

import coil.map.Mapper
import coil.request.Options
import java.io.File

/**
 * `file://` adresy v aplikaci vznikají prostým spojením s cestou, bez kódování (viz
 * [ChapterStorage.listPageUrls]). Coil by takový text rozebral jako URI: název složky
 * `0009 - #009 ...` uřízne na `#` a `%` zkusí dekódovat, takže soubor nenajde.
 */
class LocalFileMapper : Mapper<String, File> {
    override fun map(data: String, options: Options): File? =
        if (data.startsWith(PREFIX)) File(data.removePrefix(PREFIX)) else null

    private companion object {
        const val PREFIX = "file://"
    }
}
