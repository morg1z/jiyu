-- Incremental delta sync + server-side timestamp skew protection + advisor hygiene
-- (Audit DATA-04, DATA-17, DATA-11, Supabase Performance Advisor).

CREATE SEQUENCE IF NOT EXISTS public.sync_change_seq AS BIGINT START WITH 1 INCREMENT BY 1;

REVOKE ALL ON SEQUENCE public.sync_change_seq FROM PUBLIC, anon;
GRANT USAGE, SELECT ON SEQUENCE public.sync_change_seq TO authenticated, service_role;

ALTER TABLE public.manga_sync
  ADD COLUMN IF NOT EXISTS server_seq BIGINT NOT NULL DEFAULT nextval('public.sync_change_seq');
ALTER TABLE public.chapter_sync
  ADD COLUMN IF NOT EXISTS server_seq BIGINT NOT NULL DEFAULT nextval('public.sync_change_seq');

CREATE INDEX IF NOT EXISTS idx_manga_sync_user_server_seq
  ON public.manga_sync (user_id, server_seq);
CREATE INDEX IF NOT EXISTS idx_chapter_sync_user_server_seq
  ON public.chapter_sync (user_id, server_seq);
CREATE INDEX IF NOT EXISTS idx_chapter_sync_user_manga_id
  ON public.chapter_sync (user_id, manga_id, id);
CREATE INDEX IF NOT EXISTS idx_library_backups_user_id
  ON public.library_backups (user_id);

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
