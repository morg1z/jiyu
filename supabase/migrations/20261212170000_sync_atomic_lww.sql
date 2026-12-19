-- Atomická synchronizace s deterministickým LWW (JIYU-02 / JIYU-05).
--
-- Dosud klient posílal změny jako plain upsert: mezi přečtením vzdáleného stavu a zápisem
-- vznikala mezera, ve které mohlo jiné zařízení přepsat novější data staršími (read-compare-
-- upsert není atomický), a shodné časové razítko z dvou zařízení nemělo tie-break - každé
-- si nechalo svůj stav a řádek divergoval trvale.
--
-- Tahle migrace:
--   1. přidává writer_id (stabilní id zařízení, které změnu zapsalo - lexikografický
--      tie-break při shodném updated_at) a revision (počítadlo aplikovaných zápisů,
--      diagnostika ztracených aktualizací),
--   2. zavádí RPC sync_push, která celou dávku (manga + kapitoly) aplikuje v JEDNÉ
--      transakci a každý řádek jako compare-and-set na klíči (updated_at, writer_id) -
--      sloupec se přepíše jen příchozím lexikograficky NOVĚJŠÍM klíčem.
--
-- Klient má legacy fallback (plain upsert) pro server bez této migrace, takže nasazení
-- není časově kritické - ale bez ní atomicita ani tie-break nefungují.
--
-- Staré řádky dostávají writer_id '' = neznámý writer. Ten při shodném updated_at prohrává
-- s jakýmkoli skutečným writer id (prázdný řetězec je lexikograficky nejmenší) - první
-- změna z libovolného zařízení řádek "osvojí" a od té chvíle je tie-break deterministický.

alter table public.manga_sync   add column if not exists writer_id text   not null default '';
alter table public.manga_sync   add column if not exists revision  bigint not null default 0;
alter table public.chapter_sync add column if not exists writer_id text   not null default '';
alter table public.chapter_sync add column if not exists revision  bigint not null default 0;

create or replace function public.sync_push(
  manga_rows   jsonb default '[]'::jsonb,
  chapter_rows jsonb default '[]'::jsonb
)
returns jsonb
language plpgsql
security invoker
set search_path = public
as $$
declare
  applied_manga    int := 0;
  applied_chapters int := 0;
begin
  -- SECURITY INVOKER + RLS: běží pod volajícím uživatelem, RLS policy tabulek platí.
  -- user_id se navíc NEPŘEBÍRÁ z payloadu, ale vždy z auth.uid() - klient nemůže
  -- zapsat řádek pod cizí účet ani omylem.

  with incoming as (
    select
      r->>'id'                                as id,
      r->>'source_id'                         as source_id,
      r->>'url'                               as url,
      r->>'title'                             as title,
      r->>'cover_url'                         as cover_url,
      coalesce((r->>'in_library')::boolean, false) as in_library,
      coalesce((r->>'updated_at')::bigint, 0) as updated_at,
      coalesce(r->>'writer_id', '')           as writer_id
    from jsonb_array_elements(manga_rows) as r
  ), upserted as (
    insert into public.manga_sync as ms
      (id, user_id, source_id, url, title, cover_url, in_library, updated_at, writer_id, revision)
    select id, auth.uid(), source_id, url, title, cover_url, in_library, updated_at, writer_id, 1
    from incoming
    on conflict (id, user_id) do update set
      source_id   = excluded.source_id,
      url         = excluded.url,
      title       = excluded.title,
      cover_url   = excluded.cover_url,
      in_library  = excluded.in_library,
      updated_at  = excluded.updated_at,
      writer_id   = excluded.writer_id,
      revision    = ms.revision + 1
    -- compare-and-set: přepis jen lexikograficky novějším klíčem (čas, writer).
    -- Shodný klíč = stejný zapis (echo zpátky z jiného zařízení) = no-op. PostgreSQL
    -- row comparison je lexikografické, přesně jak LWW potřebuje.
    where (excluded.updated_at, excluded.writer_id) > (ms.updated_at, ms.writer_id)
    returning 1
  )
  select count(*) into applied_manga from upserted;

  with incoming as (
    select
      r->>'id'                                as id,
      r->>'manga_id'                          as manga_id,
      coalesce((r->>'read')::boolean, false)  as read,
      coalesce((r->>'last_page_read')::int, 0) as last_page_read,
      coalesce((r->>'updated_at')::bigint, 0) as updated_at,
      coalesce(r->>'writer_id', '')           as writer_id
    from jsonb_array_elements(chapter_rows) as r
  ), upserted as (
    insert into public.chapter_sync as cs
      (id, user_id, manga_id, read, last_page_read, updated_at, writer_id, revision)
    select id, auth.uid(), manga_id, read, last_page_read, updated_at, writer_id, 1
    from incoming
    on conflict (id, user_id) do update set
      manga_id       = excluded.manga_id,
      read           = excluded.read,
      last_page_read = excluded.last_page_read,
      updated_at     = excluded.updated_at,
      writer_id      = excluded.writer_id,
      revision       = cs.revision + 1
    where (excluded.updated_at, excluded.writer_id) > (cs.updated_at, cs.writer_id)
    returning 1
  )
  select count(*) into applied_chapters from upserted;

  return jsonb_build_object('applied_manga', applied_manga, 'applied_chapters', applied_chapters);
end;
$$;

-- Least privilege: funkce je pro přihlášené klienty appky, ne pro anon/PUBLIC.
revoke all on function public.sync_push(jsonb, jsonb) from public;
grant execute on function public.sync_push(jsonb, jsonb) to authenticated;

-- Pozn.: funkce běží v transakci volajícího požadavku (PostgREST), takže buď se aplikuje
-- celá dávka, nebo nic - i kdyby jeden řádek payloadu byl vadný, žádná poloviční aplikace.
