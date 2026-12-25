package com.haise.jiyu.util

import com.haise.jiyu.source.SourceRateLimitedException
import org.json.JSONException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Mapuje výjimky ze zdrojů (MangaDex/ComicK/MangaPlus/Madara) na srozumitelnou
 * českou hlášku, aby uživatel viděl "server neodpovídá" místo syrové
 * Java výjimky nebo obecného "Chyba sítě" pro všechno.
 */
fun Throwable.toFriendlyMessage(): String = when (this) {
    is SourceRateLimitedException -> if (retryAfterMs > 0) {
        "Příliš mnoho požadavků - zkus to znovu za ${(retryAfterMs / 1000).coerceAtLeast(1)}s"
    } else {
        "Příliš mnoho požadavků - zkus to znovu za chvíli"
    }
    is NoNetworkException                 -> "Bez připojení k internetu"
    is UnknownHostException               -> "Server nedostupný nebo špatná adresa zdroje"
    is SocketTimeoutException             -> "Vypršel časový limit připojení"
    is CloudflareBlockedException         -> "Web zablokoval přístup z tohoto zařízení (ochrana proti robotům)"
    is CloudflareProtectedException       -> "Web je chráněný Cloudflare - ověření se nepodařilo, zkus „Vyřešit ověření“"
    is SourceParseException               -> userMessage
    is ChapterPreviewOnlyException        -> "Zdroj poskytuje mimo svůj web jen ukázku kapitoly"
    is AuthRequiredException              -> "Zdroj vyžaduje přihlášení"
    is InteractiveActionRequiredException -> "Zdroj vyžaduje akci na webu"
    is SourceMovedException               -> "Web se přestěhoval na $newHost"
    is JSONException                      -> "Web vrátil neplatnou odpověď (možná změnil strukturu)"
    is IOException                        -> when (val code = httpStatusCode()) {
        403 -> "Web zamítl přístup (HTTP 403)"
        404, 410 -> "Stránka na webu neexistuje (HTTP $code)"
        in 500..599 -> "Server zdroje má výpadek (HTTP $code)"
        null -> "Chyba sítě - zkontroluj připojení k internetu"
        else -> "Web vrátil chybu (HTTP $code)"
    }
    else -> message?.takeIf { it.isNotBlank() } ?: "Neočekávaná chyba (${this::class.simpleName})"
}
