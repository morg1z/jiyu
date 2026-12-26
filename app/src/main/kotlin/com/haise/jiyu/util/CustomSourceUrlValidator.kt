package com.haise.jiyu.util

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Validátor základních URL pro vlastní zdroje (audit SRC-14): vyžaduje `http://` nebo `https://`,
 * neprázdnou veřejnou doménu a odmítá loopback, privátní, link-local, CGNAT a lokální domény
 * (`localhost`, `*.local`, `127.0.0.1`, `10.x`, `169.254.x`, `192.168.x`, `::1`, `fc00::/7`, ...).
 * Používá se při ručním přidání zdroje i při obnově ze zálohy.
 */
object CustomSourceUrlValidator {

    fun validateOrNull(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        val host = parsed.host.trim().lowercase().trimEnd('.')
        if (host.isBlank()) return null
        if (isDisallowedHost(host)) return null
        return trimmed
    }

    fun isAllowed(rawUrl: String): Boolean = validateOrNull(rawUrl) != null

    fun requireValid(rawUrl: String): String =
        validateOrNull(rawUrl)
            ?: throw IllegalArgumentException(
                "Neplatná nebo lokální adresa zdroje (povolena je jen veřejná http/https doména): $rawUrl",
            )

    internal fun isDisallowedHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
        if (host.isBlank()) return true
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host.endsWith(".home.arpa")
        ) {
            return true
        }
        // Zkontroluj doslovnou IPv4 / IPv6 adresu bez DNS dotazu (pouze syntaktické IP literály).
        parseNumericIpOrNull(host)?.let { addr ->
            return isNonPublicAddress(addr)
        }
        return false
    }

    private fun parseNumericIpOrNull(host: String): InetAddress? {
        // IPv6 vždy obsahuje ':'; IPv4 literál obsahuje jen číslice a tečky (příp. hex/octal tvar odmítneme konzervativně).
        val isIpv6 = host.contains(':')
        val isIpv4 = host.all { it in '0'..'9' || it == '.' } && host.any { it == '.' }
        val isIntegerIpv4 = host.all { it in '0'..'9' } // např. http://2130706433/ = 127.0.0.1
        if (isIntegerIpv4) return InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        if (!isIpv6 && !isIpv4) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
    }

    private fun isNonPublicAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        val bytes = addr.address
        return when (addr) {
            is Inet4Address -> isNonPublicIpv4(bytes)
            is Inet6Address -> {
                // Unique-local fc00::/7 (RFC 4193)
                val first = bytes[0].toInt() and 0xFF
                if ((first and 0xFE) == 0xFC) return true
                // IPv4-mapped IPv6 ::ffff:a.b.c.d
                if (bytes.size == 16 &&
                    (0..9).all { bytes[it].toInt() == 0 } &&
                    bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
                ) {
                    isNonPublicIpv4(bytes.copyOfRange(12, 16))
                } else {
                    false
                }
            }
            else -> true
        }
    }

    private fun isNonPublicIpv4(b: ByteArray): Boolean {
        if (b.size != 4) return true
        val o0 = b[0].toInt() and 0xFF
        val o1 = b[1].toInt() and 0xFF
        return when {
            o0 == 0 -> true // 0.0.0.0/8
            o0 == 10 -> true // 10.0.0.0/8
            o0 == 100 && o1 in 64..127 -> true // 100.64.0.0/10 CGNAT
            o0 == 127 -> true // 127.0.0.0/8
            o0 == 169 && o1 == 254 -> true // 169.254.0.0/16 link-local / metadata
            o0 == 172 && o1 in 16..31 -> true // 172.16.0.0/12
            o0 == 192 && o1 == 168 -> true // 192.168.0.0/16
            o0 >= 224 -> true // multicast / reserved
            else -> false
        }
    }
}
