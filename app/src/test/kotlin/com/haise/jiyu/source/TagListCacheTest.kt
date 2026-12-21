package com.haise.jiyu.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TagListCacheTest {

    private fun tag(id: String, kind: String? = null) = FilterTag(id = id, label = "L$id", kind = kind)

    @Test
    fun `prazdna cache vraci null`() {
        assertNull(TagListCache().get())
    }

    @Test
    fun `put a get v ramci TTL`() {
        var now = 1000L
        val c = TagListCache(ttlMs = 100, clock = { now })
        c.put(listOf(tag("a")))
        now += 50
        assertEquals(listOf(tag("a")), c.get())
    }

    @Test
    fun `po TTL expiraci vraci null`() {
        var now = 1000L
        val c = TagListCache(ttlMs = 100, clock = { now })
        c.put(listOf(tag("a")))
        now += 100
        assertNull(c.get())
    }

    @Test
    fun `prazdny seznam se necachuje - rot selektoru nezalepi cache`() {
        val c = TagListCache()
        c.put(emptyList())
        assertNull(c.get())
    }

    @Test
    fun `duplicity podle kind+id se deduplikuji - prvni vyskyt vyhrava`() {
        val c = TagListCache()
        c.put(listOf(tag("a"), tag("a"), tag("b")))
        assertEquals(listOf(tag("a"), tag("b")), c.get())
    }

    @Test
    fun `stejne id v ruznych kind se nededuplikuje`() {
        val c = TagListCache()
        c.put(listOf(tag("x", kind = "genre"), tag("x", kind = "tag")))
        assertEquals(2, c.get()?.size)
    }

    @Test
    fun `invalidate zahodi zaznam`() {
        val c = TagListCache()
        c.put(listOf(tag("a")))
        c.invalidate()
        assertNull(c.get())
    }

    @Test
    fun `novy fetch po expiraci se znovu zapise`() {
        var now = 1000L
        val c = TagListCache(ttlMs = 100, clock = { now })
        c.put(listOf(tag("a")))
        now += 150
        assertNull(c.get())
        c.put(listOf(tag("b")))
        assertEquals(listOf(tag("b")), c.get())
    }
}
