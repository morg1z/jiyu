package com.haise.jiyu.di

import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Auth wall / first-chapter 2min silence fix: bez user session má každé proxy volání
 * předem jistou 401 (translate-proxy vyžaduje role=authenticated JWT) - interceptor ji
 * vrátí synteticky bez síťového roundtripu. Před fixem každá lane každé dávky čekala
 * na skutečné zamítnutí (u vision laní i s uploadem mega base64), audit změřil ~2min
 * ticha na batch. Keyless Google-Web endpoint přes týž klienta nesmí být zasažen -
 * je to poslední záchrana odhlášeného uživatele.
 */
class TranslateAuthInterceptorTest {

    private val proxyHost = "projekt.supabase.co"

    /** Minimální fake chain - zaznamená proceed a vrátí syntetickou 200. */
    private class FakeChain(private val request: Request) : Interceptor.Chain {
        var proceededWith: Request? = null
        override fun proceed(request: Request): Response {
            proceededWith = request
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .build()
        }
        override fun request() = request
        override fun connection() = null
        override fun call() = throw UnsupportedOperationException()
        override fun connectTimeoutMillis() = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit) = this
        override fun readTimeoutMillis() = 0
        override fun withReadTimeout(timeout: Int, unit: TimeUnit) = this
        override fun writeTimeoutMillis() = 0
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit) = this
    }

    private fun chainFor(url: String): FakeChain =
        FakeChain(Request.Builder().url(url).header("Authorization", "Bearer anon-key").build())

    @Test
    fun `no session + proxy host returns synthetic 401 without network`() {
        val interceptor = AppModule.TranslateAuthInterceptor({ null }, proxyHost)
        val chain = chainFor("https://projekt.supabase.co/functions/v1/translate-proxy")

        val response = interceptor.intercept(chain)

        assertEquals(401, response.code)
        assertNull("request nesměl na síť (proceed zavolán)", chain.proceededWith)
        assertTrue(response.body?.string()?.contains("auth_required") == true)
    }

    @Test
    fun `no session + non-proxy host passes through - keyless GT must survive`() {
        val interceptor = AppModule.TranslateAuthInterceptor({ null }, proxyHost)
        val chain = chainFor("https://translate.googleapis.com/translate_a/t")

        val response = interceptor.intercept(chain)

        assertEquals(200, response.code)
        assertTrue(chain.proceededWith != null)
    }

    @Test
    fun `session + proxy host swaps bearer for the session token`() {
        val interceptor = AppModule.TranslateAuthInterceptor({ "user-jwt-token" }, proxyHost)
        val chain = chainFor("https://projekt.supabase.co/functions/v1/translate-proxy")

        val response = interceptor.intercept(chain)

        assertEquals(200, response.code)
        assertEquals("Bearer user-jwt-token", chain.proceededWith?.header("Authorization"))
    }

    @Test
    fun `session + non-proxy host passes untouched`() {
        val interceptor = AppModule.TranslateAuthInterceptor({ "user-jwt-token" }, proxyHost)
        val chain = chainFor("https://translate.googleapis.com/translate_a/t")

        interceptor.intercept(chain)

        assertEquals("Bearer anon-key", chain.proceededWith?.header("Authorization"))
    }

    @Test
    fun `null proxy host degrades to pass-through - no fail-fast on placeholder builds`() {
        val interceptor = AppModule.TranslateAuthInterceptor({ null }, null)
        val chain = chainFor("https://projekt.supabase.co/functions/v1/translate-proxy")

        val response = interceptor.intercept(chain)

        assertEquals(200, response.code)
        assertTrue(chain.proceededWith != null)
    }

    @Test
    fun `host matching is path-independent - any edge function on the project host is covered`() {
        val interceptor = AppModule.TranslateAuthInterceptor({ null }, proxyHost)
        val chain = chainFor("https://projekt.supabase.co/functions/v1/jiny-endpoint")

        val response = interceptor.intercept(chain)

        assertEquals(401, response.code)
        assertNull(chain.proceededWith)
    }
}
