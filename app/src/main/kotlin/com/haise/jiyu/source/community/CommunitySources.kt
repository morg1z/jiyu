package com.haise.jiyu.source.community

import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.arabtoons.ArabToonsSource
import com.haise.jiyu.source.komaverse.KomaVerseSource
import com.haise.jiyu.source.manhuatop.ManhuaTopSource
import com.haise.jiyu.source.madara.MadaraSource
import com.haise.jiyu.source.mangathemesia.MangaThemesiaSelectors
import com.haise.jiyu.source.mangathemesia.MangaThemesiaSource
import com.haise.jiyu.source.zeistmanga.ZeistMangaSource
import okhttp3.OkHttpClient

/**
 * Rozšířený katalog webů na sdílených šablonách Madara, MangaThemesia a ZeistManga (38 + 40 + 10). Jsou to jen řádky s údaji
 * o webu (adresa, jazyk, typ, 18+ a odchylky v URL/datu) nad našimi vlastními šablonami [MadaraSource] a
 * [MangaThemesiaSource] - žádný parser navíc. Seznam vznikl porovnáním veřejně známých webů na těchto
 * šablonách a každý zápis se před přidáním ověřil živým během (`LiveSourceSmokeTest`, výsledek v
 * `docs/community-sources.md`); rozbité a za Cloudflare výzvou uzamčené weby v něm nejsou.
 *
 * Tyhle zdroje se nepoužívají v globálním hledání ani při hledání zdroje pro ComicK (stovky webů by
 * každý dotaz zatížily) - jsou dostupné v Procházet a filtrují se podle jazyka a typu.
 */
object CommunitySources {

    fun build(client: OkHttpClient, jsRunner: com.haise.jiyu.util.JsRunner? = null): List<MangaSource> {
        fun m(
            id: String, name: String, url: String, lang: String,
            type: String = "MANGA", adult: Boolean = false, list: String = "manga", tag: String = "genre", date: String? = null,
            tags: Boolean = true, pagination: Boolean = true, sorts: Boolean = true, broken: String? = null,
        ) = MadaraSource(
            id = id, name = name, baseUrl = url, client = client, contentTypeOverride = type, isAdultOverride = adult,
            listPath = list, tagPrefix = tag, languageOverride = lang, datePattern = date, inGlobalSearch = false,
            supportsTags = tags, hasPagination = pagination, supportsSorts = sorts,
            isBroken = broken != null, brokenReason = broken,
        )

        fun t(
            id: String, name: String, url: String, lang: String,
            type: String = "MANGA", adult: Boolean = false, list: String = "manga", date: String? = null,
            netShield: Boolean = false, tags: Boolean = true, pagination: Boolean = true, broken: String? = null,
            legacyHosts: Set<String> = emptySet(),
            selectors: MangaThemesiaSelectors = MangaThemesiaSelectors(),
        ) = MangaThemesiaSource(
            id = id, name = name, baseUrl = url, client = client, selectors = selectors,
            contentTypeOverride = type, isAdultOverride = adult,
            languageOverride = lang, listPath = list, datePattern = date, inGlobalSearch = false,
            netShield = netShield, jsRunner = jsRunner, supportsTags = tags, hasPagination = pagination,
            isBroken = broken != null, brokenReason = broken, legacyHosts = legacyHosts,
        )

        fun z(
            id: String, name: String, url: String, lang: String,
            type: String = "MANGA", adult: Boolean = false, cat: String = "Series",
            page: String = ZeistMangaSource.DEFAULT_SELECT_PAGE, tags: String = ZeistMangaSource.DEFAULT_SELECT_TAGS,
            tagFilter: Boolean = true,
        ) = ZeistMangaSource(
            id = id, name = name, baseUrl = url, client = client, contentTypeOverride = type, isAdultOverride = adult,
            languageOverride = lang, mangaCategory = cat, selectPage = page, selectTags = tags,
            supportsTags = tagFilter,
        )

        return listOf(
        m("ext:allporn_comic", "AllPornComic", "https://allporncomic.com", "en", adult = true, list = "porncomic", tag = "porncomic-category", date = "MMMM dd, yyyy"),
        m("ext:apoll_comics", "ApollComics", "https://apollcomics.es", "es", adult = true, tag = "manga-genre", tags = false),
        // ArabToons - přešel z Madara (/manga/page/1/ -> 404) na Nuxt + Laravel JSON REST API
        // (/api/browse, /api/latest_releases, /api/manga/{slug}, /api/manga/{slug}/{ch}).
        // id "ext:arabtoons" zůstává zachováno pro kontinuitu knihovny (Fáze 2, 2026-12-15).
        ArabToonsSource(
            id = "ext:arabtoons", name = "ArabToons", baseUrl = "https://arabtoons.net",
            client = client, inGlobalSearch = false,
        ),
        // 3Asq - 3asq.org 301-> 3asq.online (audit 2026-11, Madara markup overen).
        // Server odpovida mimoradne pomalu (~30 s na request), sdileny
        // readTimeout 30 s je na hrane - odvozeny klient s delsim limitem
        // (sdili connection pool i dispatcher, jen prodlouzi timeouty).
        MadaraSource(
            id = "ext:asqorg", name = "3Asq", baseUrl = "https://3asq.online",
            client = client.newBuilder()
                .readTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
                .build(),
            tagPrefix = "manga-genre", languageOverride = "ar", datePattern = "d MMMM، yyyy",
            inGlobalSearch = false,
        ),
        m("ext:beyondtheataraxia", "Beyond The Ataraxia", "https://www.beyondtheataraxia.com", "it", tag = "manga-genre", date = "d MMMM yyyy"),
        m("ext:borutoexplorer", "BorutoExplorer", "https://leitor.borutoexplorer.com.br", "pt", tag = "manga-genre", date = "dd 'de' MMMMM 'de' yyyy"),
        m("ext:cat_300", "Cat300", "https://cat-300.com", "th", adult = true, tag = "manga-genre", date = "MMMM dd, yyyy"),
        // ext:comicsvalley odstranen 2026-11 - comicsvalley.com vraci HTTP 522
        // (Cloudflare origin down), mrtvy web.
        m("ext:decadencescans", "DecadenceScans", "https://reader.decadencescans.com", "en", adult = true, tag = "manga-genre"),
        m("ext:diamondfansub", "DiamondFansub", "https://diamondfansub.com", "tr", list = "seri", tag = "seri-turu", date = "d MMMM", tags = false),
        // ext:gdscans odstranen 2026-10 - gdscans.com opakovane timeout (30s+), mrtvy web.
        // GedeComix - custom Madara child theme (article.mc-card, img.mc-rpage__img; Faze 2, 2026-12-15).
        MadaraSource(
            id = "ext:gedecomix", name = "GedeComix", baseUrl = "https://gedecomix.com", client = client,
            selectors = com.haise.jiyu.source.madara.MadaraSelectors(
                listItem = "article.mc-card, div.c-tabs-item__content, div.page-item-detail",
                titleLink = "h2.mc-card__title a, .post-title a, a[href]",
                description = ".mc-summary__text, div.summary__content, div.description-summary",
                status = ".mc-tag--status, div.post-status .summary-content, .post-content_item .summary-content",
                chapterList = "li.wp-manga-chapter, .mc-chapter",
                pageImage = "img.mc-rpage__img, div.reading-content img, div.page-break img",
            ),
            isAdultOverride = true, listPath = "porncomic", tagPrefix = "comics-tag",
            languageOverride = "en", inGlobalSearch = false, supportsTags = false,
        ),
        m("ext:harmonyscan", "HarmonyScan", "https://harmony-scan.fr", "fr", tag = "manga-genre", broken = "Domena harmony-scan.fr je mrtva (NXDOMAIN, audit 2026-12)"),
        m("ext:hentaixyuri", "HentaiXYuri", "https://hentaixyuri.com", "en", adult = true, tag = "manga-genre"),
        m("ext:hhentaifr", "H-Hentai", "https://hhentai.fr", "fr", adult = true, tag = "manga-genre", broken = "Domena hhentai.fr je mrtva (NXDOMAIN, audit 2026-12)"),
        m("ext:ksgroupscans", "KsGroupScans", "https://ksgroupscans.com", "en", tag = "manga-genre"),
        m("ext:lhtranslation", "LhTranslation", "https://lhtranslation.net", "en", tag = "manga-genre", broken = "Skupina ukoncila cinnost - web je relikt s prazdnym katalogem (jen oznameni z 2021, manga-list prazdny; overeno live 2026-12-23)"),
        // Manga18x - vsechny kapitoly (overeno zive 14/14 titulu popular + latest, 2026-12-23)
        // odkazuji na zastarale http://manhwaclub.net/wp-content/uploads/WP-manga/data/...
        // cesty po prehashovani uloziste na manhwaclub.net, ktere 302 presmerovavaji na HTML
        // homepage https://manhwaclub.net/ (necitelne i v prohlizeci).
        m("ext:manga18x", "Manga18x", "https://manga18x.net", "en", adult = true, tag = "manga-genre", broken = "Vsechny kapitoly odkazuji na smazane cesty na manhwaclub.net (302 -> HTML homepage, overeno zive 2026-12-23)"),
        m("ext:mangacrazy", "MangaCrazy", "https://mangacrazy.net", "en", adult = true, tag = "manga-genre"),
        m("ext:mangaeclipse", "MangaEclipse", "https://mangaeclipse.com", "en", tag = "manga-genre"),
        m("ext:mangaforfree", "MangaForFree", "https://mangaforfree.com", "en", adult = true, tag = "manga-genre"),
        m("ext:mangahub", "MangaHub", "https://mangahub.fr", "fr", adult = true, tag = "manga-genre", date = "d MMMM yyyy", tags = false),
        m("ext:mangamaniacs", "MangaManiacs", "https://mangamaniacs.org", "en", adult = true, tag = "manga-genre"),
        m("ext:manhwa68", "Manhwa68", "https://manhwa68.com", "en", adult = true, tag = "manga-genre"),
        // Manhwaz (manhwaz.com) — obnoven 2026-12-15 (dříve odstraněn 2026-08-24 kvůli TCP timeoutu).
        // Standardní Madara (/manga/{slug}/, /ajax/chapters/), ale WAF blokuje /page/N/?s=... (HTTP 403),
        // zatímco /?s=...&post_type=wp-manga (&paged=N) vrací 200; žánrový archiv je /genres/{slug}/
        // a div.post-status má jako první .summary-content rok vydání (Release) místo Status.
        MadaraSource(
            id = "ext:manhwaz",
            name = "Manhwaz",
            baseUrl = "https://manhwaz.com",
            client = client,
            selectors = com.haise.jiyu.source.madara.MadaraSelectors.DEFAULT.copy(
                status = "div.post-content_item:has(h5:contains(Status)) .summary-content, div.post-status .summary-content",
            ),
            contentTypeOverride = "MANHWA",
            listPath = "manga",
            tagPrefix = "genres",
            popularUrl = { root, page, orderby ->
                if (page <= 1) "$root/manga/?m_orderby=$orderby" else "$root/manga/page/$page/?m_orderby=$orderby"
            },
            searchUrl = { root, query, page ->
                val q = java.net.URLEncoder.encode(query, "UTF-8")
                if (page <= 1) "$root/?s=$q&post_type=wp-manga" else "$root/?s=$q&post_type=wp-manga&paged=$page"
            },
            genreUrl = { root, slug, page ->
                if (page <= 1) "$root/genres/$slug/" else "$root/genres/$slug/page/$page/"
            },
            languageOverride = "en",
            inGlobalSearch = false,
        ),
        // (ext:manhwatoon odstranen 2026-10: manhwatoon.com 301-> manhwatoon.me, ktery je nedostupny - mrtvy web.)
        m("ext:marmota", "Marmota", "https://marmota.me", "es", type = "COMIC", list = "comic", tag = "genero", date = "d 'de' MMMMM 'de' yyyy"),
        m("ext:mundo_manhwa", "MundoManhwa", "https://mundomanhwa.com", "es", tag = "manga-genre"),
        m("ext:paritehaber", "Paritehaber", "https://www.paritehaber.com", "en", adult = true, tag = "manga-genre"),
        m("ext:petrotechsociety", "Petrotech Society", "https://www.petrotechsociety.org", "en", adult = true, tag = "manga-genre"),
        m("ext:ragnarokscanlation", "RagnarokScanlation", "https://ragnarokscanlation.org", "es", tag = "manga-genre"),
        m("ext:richtoscan", "RichtoScan", "https://r1.richtoon.top", "es", tag = "manga-generos", tags = false),
        m("ext:s2manga", "S2Read", "https://s2read.com", "en", tag = "manga-genre", date = "MMMM dd, yyyy", broken = "Domena s2read.com je mrtva (NXDOMAIN, audit 2026-12)"),
        // SamuraiScan - archivni strankovani i razeni web ignoruje (page=N i m_orderby
        // vraci identicky obsah - audit DUP + latest==popular).
        m("ext:samuraiscan", "SamuraiScan", "https://samuraiscan.com", "es", list = "read", tag = "manga-genre", tags = false, pagination = false, sorts = false, broken = "Sluzba ukoncena - samuraiscan.com presmerovava na facebook.com (inventura JIYU-61 2026-07)"),
        m("ext:tankouhentai", "TankouHentai", "https://tankouhentai.com", "pt", adult = true, tag = "manga-genre", date = "dd 'de' MMMMM 'de' yyyy", tags = false),
        m("ext:toonizy", "Toonizy", "https://toonizy.com", "en", adult = true, list = "webtoon", tag = "manga-genre", date = "MMM d, yy"),
        // ManhuaTop - přešel z Madara (/manhua/page/1/?m_orderby=views -> 422) na Next.js
        // App Router s JSON discovery API (/api/discovery, /api/genres) a ?tab=chapters SSR.
        // id "ext:topmanhua" i URL /manhua/{slug}/ zůstávají zachovány (Fáze 2, 2026-12-15).
        ManhuaTopSource(
            id = "ext:topmanhua", name = "ManhuaTop", baseUrl = "https://manhuatop.org",
            client = client, inGlobalSearch = false,
        ),
        m("ext:tortugaceviri", "TortugaCeviri", "https://tortugaceviri.com", "tr", tag = "manga-genre", tags = false),
        m("ext:trmangaoku", "TrMangaOku", "https://trmangaoku.com", "tr", tag = "tur", tags = false),
        // Arenascans přešel na child-theme karty `li.mrc-title` (`strong.mrc-title__name`, ověřeno živě 2026-12-26).
        t("ext:arenascans", "Arenascans", "https://arenascan.com", "en",
            selectors = MangaThemesiaSelectors(
                listItem = "li.mrc-title, .bsx",
                listTitle = ".mrc-title__name, .tt",
                listContainer = ".mrc-grid, .listupd, .bixbox, .postbody",
            )),
        t("ext:asialotuss", "AsiaLotuss", "https://asialotuss.com", "es"),
        t("ext:bymichiby", "Bymichiby", "https://bymichiby.com", "es", adult = true),
        t("ext:dojing", "Dojing", "https://dojing.net", "id", adult = true, date = "MMM d, yyyy"),
        // ElfToon presunut do vlastni tridy ElfToonSource (CSR web s internim JSON API,
        // Themesia template nefunguje) - id "ext:elftoon" zustava kvuli knihovne.
        t("ext:gaiatoon", "GaiaToon", "https://gaiatoon.com", "tr"),
        t("ext:hijalacom", "Hijalacom", "https://hijala.com", "ar", broken = "Sluzba ukoncena - hijala.com presmerovava na discord.com (inventura JIYU-61 2026-07)"),
        // Scanlatorska skupina se rebrandovala: izanamiscans.my.id vraci statickou
        // stranku "Izanami Scans Kini Menjadi Asmori" s odkazem na asmori.my.id a
        // katalog 404uje (audit 2026-12-23). Novy web zije, ALE bezi na uplne jine
        // platforme - WordPress "comic-theme" (serie /komik/slug/, cteni /baca/slug-chapter-NN/),
        // zadne themesia/zeist signatury - stavajici engine nesedi ani po presmerovani
        // domeny. Plnohodnotna oprava = nova implementace parseru.
        t("ext:izanamiscans", "IzanamiScans", "https://izanamiscans.my.id", "id",
            broken = "Rebrand na asmori.my.id - nova WordPress comic-theme platforma, vyzaduje reimplementaci parseru (audit 2026-12-23)"),

        t("ext:kanzenin", "Kanzenin", "https://kanzenin.info", "id", adult = true),
        // KofiScans - isekaikomik.com 301 presmerovava vsechno na
        // ch1.isekaikomik.site (audit 2026-10); oba hosty dlouhodobe vraci
        // Cloudflare HTTP 523 (origin unreachable, overeno 2026-12-14 i 2026-12-15).
        t("ext:kofiscans", "KofiScans", "https://ch1.isekaikomik.site", "id", broken = "Origin nedostupny - ch1.isekaikomik.site i isekaikomik.com trvale vraci Cloudflare HTTP 523 (re-check 2026-12-15)"),
        // KomBatch - kombatch.cc 301-> kumapoi.cc a presel z MangaThemesia na
        // KomaVerse CSR SPA s verejnym JSON API (/api/latest, /api/series, /api/read).
        // id "ext:kombatch" zustava kvuli kontinuite knihovnich zaznamu.
        KomaVerseSource(
            id = "ext:kombatch", name = "KomBatch (Kumapoi)", baseUrl = "https://kumapoi.cc",
            client = client, languageOverride = "id", isAdultOverride = true, inGlobalSearch = false,
        ),
        // Komikindo.live - presun domeny komikindo.live 301-> komikindo.blog (overeno zive
        // 2026-12-23); obrazky na *.linksaya.com vraci 403 se starym komikindo.live a 200
        // s Refererem https://komikindo.blog/. id zustava kvuli kontinuite knihovny.
        // Znama limitace: STARE kapitoly hotlinkuji komik.fajarsumatera.com, ktery je plne
        // za Cloudflare WAF - 403 pro kazdeho klienta v kazde variante (zadny/platny referer,
        // desktop i Googlebot UA, overeno 2026-12-23). Neresitelne klientem; nove kapitoly
        // na img8.linksaya.com funguji.
        t(
            "ext:komikindo_live", "Komikindo.live", "https://komikindo.blog", "id", adult = true, date = "MMMM d, yyyy",
            legacyHosts = setOf("komikindo.live", "www.komikindo.live"),
        ),
        // KomikStation - WAF blokuje klasicke "?s=" (403), ale path search
        // "/search/{q}/" funguje (overeno zive, audit 2026-10).
        MangaThemesiaSource(
            "ext:komikstation", "KomikStation", "https://komikstation.org", client,
            languageOverride = "id", datePattern = "MMM d, yyyy", inGlobalSearch = false,
            searchUrl = { root, q, p -> if (p <= 1) "$root/search/$q/" else "$root/search/$q/page/$p/" },
        ),
        t("ext:lamimanga", "LamiManga", "https://mangalami.com", "th", broken = "Domena mangalami.com je mrtva (NXDOMAIN, audit 2026-12)"),
        // Luvyaa - presun domeny v4.luvyaa.co -> v6.luvyaa.co (Faze 2, 2026-12-15; za CF Managed Challenge).
        t(
            "ext:luvyaa", "Luvyaa", "https://v6.luvyaa.co", "id", adult = true, date = "MMM d, yyyy",
            legacyHosts = setOf("v4.luvyaa.co", "v5.luvyaa.co", "luvyaa.co", "www.luvyaa.co"),
        ),
        // ext:makimaaaaa odstranen 2026-11 - web vypnul archiv "/manga/" uplne
        // (404 i bez parametru); prochazi jen pres "?s=" a "/genres/{slug}/",
        // coz sablona jako vychozi vypis nedokaze.
        // ext:mangatx_cc odstranen 2026-11 - mangatx.cc ma rozbitou SSL
        // konfiguraci (hostname not verified), domena mrtva.
        // LectorMiau - presun domeny leemiau.com -> leer.lectovela.com (301 redirect,
        // overeno 2026-12-23; stejny MangaThemesia engine - listupd/bs/bsx markup).
        t(
            "ext:miauscan", "LectorMiau", "https://leer.lectovela.com", "es",
            legacyHosts = setOf("leemiau.com", "www.leemiau.com"),
        ),
        t("ext:nirvanamanga", "NirvanaManga", "https://nirvanamanga.com", "tr", broken = "Neplatny SSL certifikat originu - nirvanamanga.com trvale vraci Cloudflare HTTP 526 (re-check 2026-12-15)"),
        t("ext:noromax", "Noromax", "https://noromax02.my.id", "id"),
        t("ext:origamiorpheans", "Origami Orpheans", "https://origami-orpheans.com", "pt", broken = "Domena origami-orpheans.com je mrtva (NXDOMAIN, audit 2026-12)"),
        t("ext:rackusreads", "RackusReads", "https://rackusreads.com", "en"),
        t("ext:ravenscans", "RavenScans", "https://ravenscans.org", "en", date = "MMM d, yyyy"),
        t("ext:reapertrans", "ReaperTrans", "https://reapertrans.com", "th", broken = "Reaper Translations trvale ukonceno (NXDOMAIN; sestersky Reaper Scans dostal C&D od Kakao 2025-05, audit 2026-12)"),
        t("ext:sasangeyou", "Sasangeyou", "https://sasangeyou.net", "id", adult = true),
        // SekteDoujin - presel z MangaThemesia (/manga/ -> 404) na stejny
        // KomaVerse CSR SPA engine jako kumapoi.cc (/api/latest, /api/series, /api/read).
        KomaVerseSource(
            id = "ext:sektedoujin", name = "SekteDoujin", baseUrl = "https://sektedoujin.cc",
            client = client, languageOverride = "id", isAdultOverride = true, inGlobalSearch = false,
        ),
        t("ext:sereinscan", "SereinScan", "https://sereinscan.com", "tr"),
        t("ext:shijiescans", "ShijieScans", "https://shijiescans.com", "tr", list = "seri"),
        t("ext:shojoscans", "ShojoScans", "https://violetscans.com", "en", list = "comics"),
        t("ext:toomtammanga", "ToomtamManga", "https://toomtam-manga.com", "th", adult = true),
        t("ext:toonhunter", "ToonHunter", "https://toonhunter.com", "th", adult = true, date = "MMM d, yyyy"),
        // Mixed zdroj: tsundoku.com.br je prekladatelska skupina dominantne novel
        // ("Traducao de Light Novels, Web Novels e Mangas", polozky "Type: Novel"),
        // ale hosti i manga sekce. Multi-tag = discovery v obou kategoriich; primarni
        // MANGA zachovava dosavadni scraping chovani (per-titul typ stejne dotezi
        // detail serie z pole "Type"). Audit tagu 2026-12.
        t("ext:tsundoku", "Tsundoku", "https://tsundoku.com.br", "pt", type = "MANGA|NOVEL", date = "MMM d, yyyy"),
        z("ext:datgarscanlation", "DatgarScanlation", "https://datgarscanlation.blogspot.com", "es", tagFilter = false),
        // DuoScanlators - blog vubec nepouziva Blogger labely (filtr vraci
        // identicky listing, protoze label hodnota nikam nevede) - audit 2026-10.
        z("ext:duoscanlators", "DuoScanlators", "https://duoscanlators.blogspot.com", "pt", tagFilter = false),
        z("ext:heckscans", "HeckScans", "https://heckscans.blogspot.com", "pt"),
        z("ext:ler999", "Ler999", "https://ler999.blogspot.com", "pt"),
        z("ext:lonertl", "LonerTranslations", "https://loner-tl.blogspot.com", "ar", tagFilter = false),
        z("ext:ngamenkomik", "NgamenKomik", "https://ngamenkomik05.blogspot.com", "id", tagFilter = false),
        // Typ opraven z COMIC na MANGA default (audit tagu 2026-12): web je turecka manga
        // scanlation skupina na ZeistManga sablone (headliner Hajime no Ippo, "Turkce Manga
        // ve Cizgi Roman") - zadne western comics. Puvodni type="COMIC" byl explicitni omyl.
        z("ext:shadowceviri", "ShadowCeviri", "https://shadowceviri.blogspot.com", "tr", tagFilter = false),
        z("ext:wolfscanbr", "WolfScanBr", "https://wolfscanbr.blogspot.com", "pt", tagFilter = false),
        z("ext:xsanomanga", "XsanoManga", "https://www.xsano-manga.com", "ar", tagFilter = false),
        )
    }
}
