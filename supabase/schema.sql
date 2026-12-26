-- Jiyū Cloud Schema - AKTUÁLNÍ STAV živého projektu (Supabase "jiyu"), stav k 2026-12-26 po migraci
-- 20261226170616_incremental_delta_sync (server_seq + delta-pull RPC + server-side skew guard + FK index
-- na library_backups). Předchozí stavy: 20261212170000_sync_atomic_lww, 20260920134343_harden_rls_indexes_grants
-- a 20260924120000_fk_cascade_uuid_types (FK mají ON DELETE CASCADE, user_id je všude UUID).
--
-- Tenhle soubor je souhrn stavu, ne postup: nové změny se dělají jako migrace ve složce supabase/migrations
-- (a aplikují se na projekt), tenhle přehled se pak aktualizuje. Dřív se v něm popisovala tabulka `profiles` a
-- trigger `handle_new_user`, které v živé databázi vůbec neexistují, a chyběly tabulky, které existují -
-- při obnově projektu z něj by vznikla jiná databáze.
--
-- Skutečně používané appkou: manga_sync, chapter_sync (synchronizace knihovny) a translate_usage (denní strop
-- překladové proxy). library_backups, public_manga_lists a user_settings_sync appka zatím nepoužívá (prázdné).

-- ── sync_change_seq ──────────────────────────────────────────────────────────
CREATE SEQUENCE IF NOT EXISTS public.sync_change_seq AS BIGINT START WITH 1 INCREMENT BY 1;
REVOKE ALL ON SEQUENCE public.sync_change_seq FROM PUBLIC, anon;
GRANT USAGE, SELECT ON SEQUENCE public.sync_change_seq TO authenticated, service_role;

-- ── manga_sync ───────────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS public.manga_sync (
  id          TEXT    NOT NULL,
  user_id     UUID    NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
  source_id   TEXT    NOT NULL,
  url         TEXT    NOT NULL,
  title       TEXT    NOT NULL,
  cover_url   TEXT,
  in_library  BOOLEAN NOT NULL DEFAULT FALSE,
  updated_at  BIGINT  NOT NULL,
  writer_id   TEXT    NOT NULL DEFAULT '',
  revision    BIGINT  NOT NULL DEFAULT 0,
  server_seq  BIGINT  NOT NULL DEFAULT nextval('public.sync_change_seq'),
  PRIMARY KEY (id, user_id)
);
CREATE INDEX IF NOT EXISTS idx_manga_sync_user_updated ON public.manga_sync (user_id, updated_at);
CREATE INDEX IF NOT EXISTS idx_manga_sync_user_server_seq ON public.manga_sync (user_id, server_seq);
ALTER TABLE public.manga_sync ENABLE ROW LEVEL SECURITY;
CREATE POLICY "Users manage own manga_sync" ON public.manga_sync
  FOR ALL TO authenticated
  USING ((select auth.uid()) = user_id) WITH CHECK ((select auth.uid()) = user_id);

-- ── chapter_sync ─────────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS public.chapter_sync (
  id              TEXT    NOT NULL,
  user_id         UUID    NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
  manga_id        TEXT    NOT NULL,
  read            BOOLEAN NOT NULL DEFAULT FALSE,
  last_page_read  INTEGER NOT NULL DEFAULT 0,
  updated_at      BIGINT  NOT NULL,
  writer_id       TEXT    NOT NULL DEFAULT '',
  revision        BIGINT  NOT NULL DEFAULT 0,
  server_seq      BIGINT  NOT NULL DEFAULT nextval('public.sync_change_seq'),
  PRIMARY KEY (id, user_id)
);
CREATE INDEX IF NOT EXISTS idx_chapter_sync_user_updated ON public.chapter_sync (user_id, updated_at);
CREATE INDEX IF NOT EXISTS idx_chapter_sync_user_server_seq ON public.chapter_sync (user_id, server_seq);
CREATE INDEX IF NOT EXISTS idx_chapter_sync_user_manga_id ON public.chapter_sync (user_id, manga_id, id);
ALTER TABLE public.chapter_sync ENABLE ROW LEVEL SECURITY;
CREATE POLICY "Users manage own chapter_sync" ON public.chapter_sync
  FOR ALL TO authenticated
  USING ((select auth.uid()) = user_id) WITH CHECK ((select auth.uid()) = user_id);

-- ── Sync triggers & RPCs (JIYU-05, audit DATA-04 / DATA-11 / DATA-17) ────────
CREATE OR REPLACE FUNCTION public.stamp_sync_server_seq()
RETURNS TRIGGER
LANGUAGE plpgsql
SET search_path = public
AS $$
DECLARE
  v_now_ms BIGINT := (extract(epoch from clock_timestamp()) * 1000)::bigint;
  v_max_allowed_ms BIGINT := v_now_ms + 300000;
BEGIN
  IF NEW.updated_at IS NULL OR NEW.updated_at < 0 THEN
    NEW.updated_at := 0;
  ELSIF NEW.updated_at > v_max_allowed_ms THEN
    NEW.updated_at := v_now_ms;
  END IF;
  NEW.server_seq := nextval('public.sync_change_seq');
  RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_manga_sync_stamp_seq ON public.manga_sync;
CREATE TRIGGER trg_manga_sync_stamp_seq
  BEFORE INSERT OR UPDATE ON public.manga_sync
  FOR EACH ROW
  EXECUTE FUNCTION public.stamp_sync_server_seq();

DROP TRIGGER IF EXISTS trg_chapter_sync_stamp_seq ON public.chapter_sync;
CREATE TRIGGER trg_chapter_sync_stamp_seq
  BEFORE INSERT OR UPDATE ON public.chapter_sync
  FOR EACH ROW
  EXECUTE FUNCTION public.stamp_sync_server_seq();

CREATE OR REPLACE FUNCTION public.sync_push(
  manga_rows   jsonb DEFAULT '[]'::jsonb,
  chapter_rows jsonb DEFAULT '[]'::jsonb
)
RETURNS jsonb
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = public
AS $$
DECLARE
  v_uid            uuid := auth.uid();
  v_now_ms         bigint := (extract(epoch from clock_timestamp()) * 1000)::bigint;
  v_max_allowed_ms bigint := v_now_ms + 300000;
  applied_manga    int := 0;
  applied_chapters int := 0;
  clamped_manga    int := 0;
  clamped_chapters int := 0;
BEGIN
  IF v_uid IS NULL THEN
    RAISE EXCEPTION 'Authentication required' USING ERRCODE = '42501';
  END IF;

  PERFORM pg_advisory_xact_lock(hashtextextended(v_uid::text, 1987));

  WITH raw_incoming AS (
    SELECT
      r->>'id'                                     AS id,
      r->>'source_id'                              AS source_id,
      r->>'url'                                    AS url,
      r->>'title'                                  AS title,
      r->>'cover_url'                              AS cover_url,
      coalesce((r->>'in_library')::boolean, false) AS in_library,
      coalesce((r->>'updated_at')::bigint, 0)      AS raw_updated_at,
      coalesce(r->>'writer_id', '')                AS writer_id
    FROM jsonb_array_elements(manga_rows) AS r
  ), sanitized AS (
    SELECT
      id, source_id, url, title, cover_url, in_library, writer_id,
      CASE
        WHEN raw_updated_at < 0 THEN 0
        WHEN raw_updated_at > v_max_allowed_ms THEN v_now_ms
        ELSE raw_updated_at
      END AS updated_at,
      (raw_updated_at < 0 OR raw_updated_at > v_max_allowed_ms) AS was_clamped
    FROM raw_incoming
  ), deduped AS (
    SELECT DISTINCT ON (id)
      id, source_id, url, title, cover_url, in_library, writer_id, updated_at
    FROM sanitized
    ORDER BY id, updated_at DESC, writer_id DESC
  ), clamp_stats AS (
    SELECT count(*) FILTER (WHERE was_clamped)::int AS clamped_cnt FROM sanitized
  ), upserted AS (
    INSERT INTO public.manga_sync AS ms
      (id, user_id, source_id, url, title, cover_url, in_library, updated_at, writer_id, revision)
    SELECT id, v_uid, source_id, url, title, cover_url, in_library, updated_at, writer_id, 1
    FROM deduped
    ON CONFLICT (id, user_id) DO UPDATE SET
      source_id   = excluded.source_id,
      url         = excluded.url,
      title       = excluded.title,
      cover_url   = excluded.cover_url,
      in_library  = excluded.in_library,
      updated_at  = excluded.updated_at,
      writer_id   = excluded.writer_id,
      revision    = ms.revision + 1
    WHERE (excluded.updated_at, excluded.writer_id) > (LEAST(ms.updated_at, v_max_allowed_ms), ms.writer_id)
    RETURNING 1
  )
  SELECT (SELECT count(*)::int FROM upserted), (SELECT clamped_cnt FROM clamp_stats)
    INTO applied_manga, clamped_manga;

  WITH raw_incoming AS (
    SELECT
      r->>'id'                                 AS id,
      r->>'manga_id'                           AS manga_id,
      coalesce((r->>'read')::boolean, false)   AS read,
      coalesce((r->>'last_page_read')::int, 0) AS last_page_read,
      coalesce((r->>'updated_at')::bigint, 0)  AS raw_updated_at,
      coalesce(r->>'writer_id', '')            AS writer_id
    FROM jsonb_array_elements(chapter_rows) AS r
  ), sanitized AS (
    SELECT
      id, manga_id, read, last_page_read, writer_id,
      CASE
        WHEN raw_updated_at < 0 THEN 0
        WHEN raw_updated_at > v_max_allowed_ms THEN v_now_ms
        ELSE raw_updated_at
      END AS updated_at,
      (raw_updated_at < 0 OR raw_updated_at > v_max_allowed_ms) AS was_clamped
    FROM raw_incoming
  ), deduped AS (
    SELECT DISTINCT ON (id)
      id, manga_id, read, last_page_read, writer_id, updated_at
    FROM sanitized
    ORDER BY id, updated_at DESC, writer_id DESC
  ), clamp_stats AS (
    SELECT count(*) FILTER (WHERE was_clamped)::int AS clamped_cnt FROM sanitized
  ), upserted AS (
    INSERT INTO public.chapter_sync AS cs
      (id, user_id, manga_id, read, last_page_read, updated_at, writer_id, revision)
    SELECT id, v_uid, manga_id, read, last_page_read, updated_at, writer_id, 1
    FROM deduped
    ON CONFLICT (id, user_id) DO UPDATE SET
      manga_id       = excluded.manga_id,
      read           = excluded.read,
      last_page_read = excluded.last_page_read,
      updated_at     = excluded.updated_at,
      writer_id      = excluded.writer_id,
      revision       = cs.revision + 1
    WHERE (excluded.updated_at, excluded.writer_id) > (LEAST(cs.updated_at, v_max_allowed_ms), cs.writer_id)
    RETURNING 1
  )
  SELECT (SELECT count(*)::int FROM upserted), (SELECT clamped_cnt FROM clamp_stats)
    INTO applied_chapters, clamped_chapters;

  RETURN jsonb_build_object(
    'applied_manga', applied_manga,
    'applied_chapters', applied_chapters,
    'clamped_manga', clamped_manga,
    'clamped_chapters', clamped_chapters,
    'server_time_ms', v_now_ms
  );
END;
$$;

CREATE OR REPLACE FUNCTION public.sync_pull_manga_delta(
  p_after_seq bigint DEFAULT 0,
  p_limit     int    DEFAULT 1000
)
RETURNS TABLE (
  id         text,
  user_id    uuid,
  source_id  text,
  url        text,
  title      text,
  cover_url  text,
  in_library boolean,
  updated_at bigint,
  writer_id  text,
  revision   bigint,
  server_seq bigint
)
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = public
AS $$
DECLARE
  v_uid   uuid := auth.uid();
  v_limit int  := LEAST(GREATEST(COALESCE(p_limit, 1000), 1), 1000);
BEGIN
  IF v_uid IS NULL THEN
    RETURN;
  END IF;

  PERFORM pg_advisory_xact_lock_shared(hashtextextended(v_uid::text, 1987));

  RETURN QUERY
    SELECT ms.id, ms.user_id, ms.source_id, ms.url, ms.title, ms.cover_url,
           ms.in_library, ms.updated_at, ms.writer_id, ms.revision, ms.server_seq
    FROM public.manga_sync ms
    WHERE ms.user_id = v_uid
      AND ms.server_seq > COALESCE(p_after_seq, 0)
    ORDER BY ms.server_seq ASC
    LIMIT v_limit;
END;
$$;

CREATE OR REPLACE FUNCTION public.sync_pull_chapter_delta(
  p_after_seq bigint DEFAULT 0,
  p_limit     int    DEFAULT 1000
)
RETURNS TABLE (
  id             text,
  user_id        uuid,
  manga_id       text,
  read           boolean,
  last_page_read int,
  updated_at     bigint,
  writer_id      text,
  revision       bigint,
  server_seq     bigint
)
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = public
AS $$
DECLARE
  v_uid   uuid := auth.uid();
  v_limit int  := LEAST(GREATEST(COALESCE(p_limit, 1000), 1), 1000);
BEGIN
  IF v_uid IS NULL THEN
    RETURN;
  END IF;

  PERFORM pg_advisory_xact_lock_shared(hashtextextended(v_uid::text, 1987));

  RETURN QUERY
    SELECT cs.id, cs.user_id, cs.manga_id, cs.read, cs.last_page_read,
           cs.updated_at, cs.writer_id, cs.revision, cs.server_seq
    FROM public.chapter_sync cs
    WHERE cs.user_id = v_uid
      AND cs.server_seq > COALESCE(p_after_seq, 0)
    ORDER BY cs.server_seq ASC
    LIMIT v_limit;
END;
$$;

CREATE OR REPLACE FUNCTION public.sync_pull_chapters_for_manga(
  p_manga_ids text[],
  p_after_id  text DEFAULT '',
  p_limit     int  DEFAULT 1000
)
RETURNS TABLE (
  id             text,
  user_id        uuid,
  manga_id       text,
  read           boolean,
  last_page_read int,
  updated_at     bigint,
  writer_id      text,
  revision       bigint,
  server_seq     bigint
)
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = public
AS $$
DECLARE
  v_uid   uuid := auth.uid();
  v_limit int  := LEAST(GREATEST(COALESCE(p_limit, 1000), 1), 1000);
BEGIN
  IF v_uid IS NULL OR p_manga_ids IS NULL OR cardinality(p_manga_ids) = 0 THEN
    RETURN;
  END IF;

  PERFORM pg_advisory_xact_lock_shared(hashtextextended(v_uid::text, 1987));

  RETURN QUERY
    SELECT cs.id, cs.user_id, cs.manga_id, cs.read, cs.last_page_read,
           cs.updated_at, cs.writer_id, cs.revision, cs.server_seq
    FROM public.chapter_sync cs
    WHERE cs.user_id = v_uid
      AND cs.manga_id = ANY(p_manga_ids)
      AND cs.id > COALESCE(p_after_id, '')
    ORDER BY cs.id ASC
    LIMIT v_limit;
END;
$$;

REVOKE ALL ON FUNCTION public.stamp_sync_server_seq() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.stamp_sync_server_seq() TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.sync_push(jsonb, jsonb) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.sync_push(jsonb, jsonb) TO authenticated;
REVOKE ALL ON FUNCTION public.sync_pull_manga_delta(bigint, int) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.sync_pull_manga_delta(bigint, int) TO authenticated;
REVOKE ALL ON FUNCTION public.sync_pull_chapter_delta(bigint, int) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.sync_pull_chapter_delta(bigint, int) TO authenticated;
REVOKE ALL ON FUNCTION public.sync_pull_chapters_for_manga(text[], text, int) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.sync_pull_chapters_for_manga(text[], text, int) TO authenticated;

-- ── user_settings_sync (zatím nepoužito) ─────────────────────────────────────
CREATE TABLE IF NOT EXISTS public.user_settings_sync (
  user_id       UUID   PRIMARY KEY REFERENCES auth.users(id) ON DELETE CASCADE,
  settings_json JSONB  NOT NULL DEFAULT '{}'::jsonb,
  updated_at    BIGINT NOT NULL DEFAULT 0
);
ALTER TABLE public.user_settings_sync ENABLE ROW LEVEL SECURITY;
CREATE POLICY "Users manage own settings" ON public.user_settings_sync
  FOR ALL TO authenticated
  USING ((select auth.uid()) = user_id) WITH CHECK ((select auth.uid()) = user_id);

-- ── library_backups (zatím nepoužito) ─────────────────────────────────────────
CREATE TABLE IF NOT EXISTS public.library_backups (
  id          UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id     UUID        NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
  backup_data JSONB       NOT NULL,
  created_at  TIMESTAMPTZ DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_library_backups_user_id ON public.library_backups (user_id);
ALTER TABLE public.library_backups ENABLE ROW LEVEL SECURITY;
CREATE POLICY "Users can manage own backups" ON public.library_backups
  FOR ALL TO authenticated
  USING (user_id = (select auth.uid())) WITH CHECK (user_id = (select auth.uid()));

-- ── public_manga_lists (zatím nepoužito) ──────────────────────────────────────
CREATE TABLE IF NOT EXISTS public.public_manga_lists (
  id          UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id     UUID        NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
  manga_id    TEXT        NOT NULL,
  manga_title TEXT        NOT NULL,
  manga_cover TEXT,
  is_public   BOOLEAN     DEFAULT FALSE,
  created_at  TIMESTAMPTZ DEFAULT now(),
  UNIQUE (user_id, manga_id)
);
ALTER TABLE public.public_manga_lists ENABLE ROW LEVEL SECURITY;
CREATE POLICY "Public or own lists are readable" ON public.public_manga_lists
  FOR SELECT TO anon, authenticated
  USING (is_public = true OR user_id = (select auth.uid()));
CREATE POLICY "Users insert own entries" ON public.public_manga_lists
  FOR INSERT TO authenticated WITH CHECK (user_id = (select auth.uid()));
CREATE POLICY "Users update own entries" ON public.public_manga_lists
  FOR UPDATE TO authenticated
  USING (user_id = (select auth.uid())) WITH CHECK (user_id = (select auth.uid()));
CREATE POLICY "Users delete own entries" ON public.public_manga_lists
  FOR DELETE TO authenticated USING (user_id = (select auth.uid()));

-- ── translate_usage ──────────────────────────────────────────────────────────
-- Denní strop pro překladovou proxy (supabase/functions/translate-proxy/index.ts).
-- STROP JE ZÁMĚRNĚ GLOBÁLNÍ (jedna řádka na den za celý projekt), ne per-uživatel: appka je osobní. Proxy běží
-- s verify_jwt=true (viz supabase/config.toml), takže volání bez platného JWT odpálí gateway; držitel anon
-- klíče z APK ale strop vyčerpat může - kdyby appku používal někdo další, je tohle první místo k předělání
-- (identifikátor volajícího do klíče).
-- K tabulce smí jen service role (edge funkce): klientským rolím jsou odebrána práva a politika "No client access"
-- je navíc výslovně zakazuje.
CREATE TABLE IF NOT EXISTS public.translate_usage (
  day           DATE PRIMARY KEY,
  request_count INTEGER NOT NULL DEFAULT 0,
  char_count    BIGINT  NOT NULL DEFAULT 0
);
ALTER TABLE public.translate_usage ENABLE ROW LEVEL SECURITY;
CREATE POLICY "No client access" ON public.translate_usage
  FOR ALL TO anon, authenticated USING (false) WITH CHECK (false);

-- Atomicky započítá jeden požadavek a vrátí, jestli se ještě vejde do denního stropu. Limity chodí jako parametry
-- (rozhoduje se o nich v index.ts).
CREATE OR REPLACE FUNCTION public.increment_translate_usage(
  p_chars                INTEGER,
  p_daily_char_limit     BIGINT,
  p_daily_request_limit  INTEGER
)
RETURNS BOOLEAN
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path TO 'public'
AS $function$
declare
  v_count integer;
  v_chars bigint;
begin
  insert into public.translate_usage (day, request_count, char_count)
  values (current_date, 1, p_chars)
  on conflict (day) do update
    set request_count = translate_usage.request_count + 1,
        char_count = translate_usage.char_count + excluded.char_count
  returning request_count, char_count into v_count, v_chars;

  return v_count <= p_daily_request_limit and v_chars <= p_daily_char_limit;
end;
$function$;

-- Vrátí do denního ZNAKOVÉHO stropu znaky za pokus, při kterém upstream nic nevygeneroval (viz refundQuota v
-- index.ts). Počet požadavků se ZÁMĚRNĚ nevrací: je to pojistka proti rozjeté smyčce a ta se skládá z neúspěšných
-- pokusů. `greatest(0, ...)` hlídá pokus, který začne před půlnocí a vrátí se po ní.
CREATE OR REPLACE FUNCTION public.refund_translate_usage(p_chars INTEGER)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path TO 'public'
AS $function$
begin
  update public.translate_usage
     set char_count = greatest(0, char_count - p_chars)
   where day = current_date;
end;
$function$;

REVOKE EXECUTE ON FUNCTION public.increment_translate_usage(INTEGER, BIGINT, INTEGER) FROM PUBLIC, anon, authenticated;
REVOKE EXECUTE ON FUNCTION public.refund_translate_usage(INTEGER) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.increment_translate_usage(INTEGER, BIGINT, INTEGER) TO service_role;
GRANT EXECUTE ON FUNCTION public.refund_translate_usage(INTEGER) TO service_role;

-- ── Oprávnění tabulek (viz migrace 20260920134343) ───────────────────────────
-- anon: jen SELECT na public_manga_lists (RLS pouští jen veřejné řádky). authenticated: SELECT/INSERT/UPDATE/DELETE
-- (řádky omezuje RLS), bez TRUNCATE/TRIGGER/REFERENCES. translate_usage: jen service role.
--
-- POZOR (Supabase změna od 2026-10-30): nové tabulky v public NEDOSTÁVAJÍ Data API
-- granty automaticky. Každá nová tabulka i rebuild projektu/preview/local reset
-- MUSÍ dostat explicitní GRANT tady - bez něj vrací PostgREST "permission denied"
-- i přihlášeným uživatelům (RLS pak nepomůže, grant chybí pod ním).
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM anon;
GRANT SELECT ON public.public_manga_lists TO anon;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.manga_sync TO authenticated;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.chapter_sync TO authenticated;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.user_settings_sync TO authenticated;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.library_backups TO authenticated;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.public_manga_lists TO authenticated;
REVOKE TRUNCATE, TRIGGER, REFERENCES ON ALL TABLES IN SCHEMA public FROM authenticated;
REVOKE ALL ON public.translate_usage FROM anon, authenticated;
