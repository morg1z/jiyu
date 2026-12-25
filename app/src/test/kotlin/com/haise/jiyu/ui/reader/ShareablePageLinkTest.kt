package com.haise.jiyu.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShareablePageLinkTest {

    @Test
    fun `web page address is shared as is`() {
        assertEquals("https://cdn.example/1.jpg?t=2", shareablePageLink("https://cdn.example/1.jpg?t=2"))
    }

    @Test
    fun `internal fragment is not shared`() {
        assertEquals("https://cdn.example/1.webp", shareablePageLink("https://cdn.example/1.webp#mplus_key=0a1b"))
    }

    @Test
    fun `downloaded page has no link to share`() {
        assertNull(shareablePageLink("/data/user/0/com.haise.jiyu/files/chapters/1.jpg"))
        assertNull(shareablePageLink("file:///data/user/0/com.haise.jiyu/files/1.jpg"))
        assertNull(shareablePageLink(""))
    }
}
