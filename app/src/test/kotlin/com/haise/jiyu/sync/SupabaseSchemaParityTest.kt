package com.haise.jiyu.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Smluvní hlídač paritní dokumentace a zabezpečení backendových artefaktů v `supabase/`
 * (audit DATA-11, SEC-08, OCR-06, OCR-08):
 * - každá RPC funkce definovaná v migracích (`supabase/migrations/`) má spustitelné DDL v `supabase/schema.sql`,
 * - `supabase/config.toml` drží `secure_password_change = true` a `verify_jwt = true` u `translate-proxy`,
 * - `translate-proxy` vynucuje reálný bajtový strop streamu a izoluje nedůvěryhodná metadata.
 */
class SupabaseSchemaParityTest {

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "supabase/schema.sql").isFile) return dir
            dir = dir.parentFile
        }
        error("Repository root with supabase/schema.sql not found from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `DATA-11 - every SQL function in migrations is present as executable DDL in schema sql`() {
        val root = repoRoot()
        val schemaSql = File(root, "supabase/schema.sql").readText()
        val migrationsDir = File(root, "supabase/migrations")
        val fnRegex = Regex(
            """create\s+or\s+replace\s+function\s+public\.([a-z0-9_]+)""",
            RegexOption.IGNORE_CASE,
        )

        val migrationFunctions = migrationsDir.listFiles { f -> f.extension == "sql" }
            .orEmpty()
            .flatMap { file -> fnRegex.findAll(file.readText()).map { it.groupValues[1].lowercase() }.toList() }
            .toSet()

        assertTrue("Expected at least sync_push and delta RPCs in migrations", migrationFunctions.isNotEmpty())
        val schemaFunctions = fnRegex.findAll(schemaSql).map { it.groupValues[1].lowercase() }.toSet()
        val missing = migrationFunctions - schemaFunctions
        assertTrue("supabase/schema.sql is missing executable DDL for functions: $missing", missing.isEmpty())
    }

    @Test
    fun `SEC-08 - supabase config keeps email signup disabled, secure_password_change and translate-proxy verify_jwt enabled`() {
        val configToml = File(repoRoot(), "supabase/config.toml").readText()
        assertTrue(
            "enable_signup under [auth.email] must stay false in supabase/config.toml (email auth retired)",
            Regex("""(?m)^\s*enable_signup\s*=\s*false\s*$""").containsMatchIn(configToml),
        )
        assertTrue(
            "secure_password_change must be true in supabase/config.toml",
            Regex("""(?m)^\s*secure_password_change\s*=\s*true\s*$""").containsMatchIn(configToml),
        )
        assertTrue(
            "translate-proxy must require verify_jwt = true in supabase/config.toml",
            Regex("""\[functions\.translate-proxy\][\s\S]*?verify_jwt\s*=\s*true""").containsMatchIn(configToml),
        )
        assertFalse(
            "additional_redirect_urls must not use wildcard jiyu://**",
            configToml.contains("\"jiyu://**\""),
        )
        assertTrue(
            "additional_redirect_urls must explicitly allowlist jiyu://auth and jiyu://email-confirmed",
            configToml.contains("\"jiyu://auth\"") && configToml.contains("\"jiyu://email-confirmed\""),
        )
    }

    @Test
    fun `OCR-06 and OCR-08 - translate-proxy enforces streamed byte limits, auth getUser verification and no wildcard CORS`() {
        val proxyTs = File(repoRoot(), "supabase/functions/translate-proxy/index.ts").readText()
        assertTrue("Missing streamed byte limit helper", proxyTs.contains("function readBodyWithByteLimit"))
        assertTrue("MAX_BODY_BYTES must be actively enforced", proxyTs.contains("bodyRead.byteLength > MAX_BODY_BYTES"))
        assertTrue("Missing untrusted context metadata delimiter", proxyTs.contains("<untrusted_context_metadata>"))
        assertTrue("Missing untrusted glossary data delimiter", proxyTs.contains("<untrusted_glossary_data>"))
        assertTrue(
            "translate-proxy must cryptographically verify JWT via supabaseAdmin.auth.getUser",
            proxyTs.contains("supabaseAdmin.auth.getUser("),
        )
        assertFalse(
            "translate-proxy must not expose wildcard Access-Control-Allow-Origin: *",
            proxyTs.contains("\"Access-Control-Allow-Origin\": \"*\""),
        )
    }
}
