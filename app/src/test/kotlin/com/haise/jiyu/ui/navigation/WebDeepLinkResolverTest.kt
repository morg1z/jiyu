package com.haise.jiyu.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WebDeepLinkResolverTest {

    @Test
    fun `parses all supported HTTPS hosts`() {
        assertEquals(
            WebDeepLinkTarget("comick", "https://api.comick.fun/comic/solo-leveling", "solo leveling"),
            WebDeepLinkResolver.parse("https://comick.io/comic/solo-leveling"),
        )
        assertEquals("comickart", WebDeepLinkResolver.parse("https://comick.art/comic/abc-123")?.sourceId)
        assertEquals(
            "https://mangadex.org/title/32d76d19-8a05-4db0-9fc2-e0b0648fe9d0",
            WebDeepLinkResolver.parse("https://www.mangadex.org/title/32D76D19-8A05-4DB0-9FC2-E0B0648FE9D0/solo-leveling")?.canonicalUrl,
        )
        assertEquals(
            "weebcentral",
            WebDeepLinkResolver.parse("https://weebcentral.com/series/01J76XY7E5/one-piece")?.sourceId,
        )
        assertEquals("mangafire", WebDeepLinkResolver.parse("https://mangafire.to/manga/berserk.xyz")?.sourceId)
        assertEquals("comix", WebDeepLinkResolver.parse("https://comix.to/title/abc-def")?.sourceId)
        assertEquals(
            "https://nhentai.net/g/177013/",
            WebDeepLinkResolver.parse("https://nhentai.net/g/177013")?.canonicalUrl,
        )
        assertEquals("hitomi", WebDeepLinkResolver.parse("https://hitomi.la/doujinshi/sample-12345.html")?.sourceId)
        assertEquals("asurascans", WebDeepLinkResolver.parse("https://asuracomic.net/series/solo-leveling-123")?.sourceId)
    }

    @Test
    fun `rejects non-HTTPS, userinfo, traversal, control chars, and unknown hosts`() {
        assertNull(WebDeepLinkResolver.parse("http://mangadex.org/title/32d76d19-8a05-4db0-9fc2-e0b0648fe9d0"))
        assertNull(WebDeepLinkResolver.parse("https://evil@mangadex.org/title/32d76d19-8a05-4db0-9fc2-e0b0648fe9d0"))
        assertNull(WebDeepLinkResolver.parse("https://comick.io/comic/../admin"))
        assertNull(WebDeepLinkResolver.parse("https://comick.io/comic/ok\nline"))
        assertNull(WebDeepLinkResolver.parse("https://evil.example/comic/solo-leveling"))
        assertNull(WebDeepLinkResolver.parse("https://nhentai.net/g/notdigits/"))
        assertNull(WebDeepLinkResolver.parse("https://mangadex.org/title/not-a-uuid"))
        assertNotNull(WebDeepLinkResolver.parse("https://comick.cc/comic/tower-of-god"))
    }
}
