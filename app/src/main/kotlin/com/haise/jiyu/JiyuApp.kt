package com.haise.jiyu

import com.haise.jiyu.util.runCatchingCancellable

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import kotlinx.coroutines.flow.first
import com.haise.jiyu.work.ChapterUpdateScheduler
import androidx.work.WorkManager
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.crashlytics
import com.haise.jiyu.data.db.TranslatedNovelDao
import com.haise.jiyu.data.db.deleteBrowsedManga
import com.haise.jiyu.data.db.TranslatedPageDao
import com.haise.jiyu.di.ImageHttpClient
import com.haise.jiyu.download.CHANNEL_DOWNLOADS
import com.haise.jiyu.source.mangaplus.MangaPlusImageFetcher
import com.haise.jiyu.work.CHANNEL_ID
import com.haise.jiyu.util.report
import dagger.hilt.android.HiltAndroidApp
import io.github.jan.supabase.SupabaseClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import javax.inject.Inject

@HiltAndroidApp
class JiyuApp : Application(), Configuration.Provider {

    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject @ImageHttpClient lateinit var imageHttpClient: dagger.Lazy<OkHttpClient>
    @Inject lateinit var translatedPageDao: dagger.Lazy<TranslatedPageDao>
    @Inject lateinit var translatedNovelDao: dagger.Lazy<TranslatedNovelDao>

    /** Souhlas s hlášením pádů - viz [initFirebase]. */
    @Inject lateinit var settings: com.haise.jiyu.settings.SettingsRepository

    /** Úklid jen prohlédnuté mangy při startu - viz [evictOldTranslationCache]. */
    @Inject lateinit var database: dagger.Lazy<com.haise.jiyu.data.db.AppDatabase>

    /** Odblokování zaseknutých stahování při startu - viz [resetStuckDownloads]. */
    @Inject lateinit var mangaRepository: dagger.Lazy<com.haise.jiyu.data.repository.MangaRepository>

    @Inject lateinit var downloadQueue: dagger.Lazy<com.haise.jiyu.download.DownloadQueue>

    /** Obnovení periodické cloud synchronizace při startu - viz [resumeBackgroundSyncIfSignedIn]. */
    @Inject lateinit var authRepository: com.haise.jiyu.auth.AuthRepository

    /** Volitelná proxy - uložené hodnoty se přenášejí do [com.haise.jiyu.source.interceptor.NetworkProxyConfig]. */
    @Inject lateinit var proxyRepository: com.haise.jiyu.source.interceptor.ProxyRepository

    /** Příznak úsporného režimu obrázků - aktualizuje se z nastavení (viz [onCreate]). */
    @Inject lateinit var imageProxyConfig: com.haise.jiyu.source.interceptor.ImageProxyConfig

    /** Příznak DNS-over-HTTPS - aktualizuje se z nastavení (viz [onCreate]). */
    @Inject lateinit var dohConfig: com.haise.jiyu.di.DnsOverHttpsConfig

    /** Správce zámku aplikace — napojený na ProcessLifecycleOwner (ON_STOP / ON_START). */
    @Inject lateinit var appLockManager: com.haise.jiyu.security.AppLockManager

    /** Region-decode řezů extrémně vysokých stránek - viz komponenty ImageLoaderu níž. */
    @Inject lateinit var pageSlicer: dagger.Lazy<com.haise.jiyu.util.PageSlicer>

    /** Paměťová cache výsledků ze zdrojů - při tlaku na paměť se uvolňuje (viz [onTrimMemory]). */
    @Inject lateinit var sourceContentCache: com.haise.jiyu.data.repository.SourceContentCache

    /** Proaktivni reseni Cloudflare vyzv na pozadi - viz [com.haise.jiyu.source.interceptor.CloudflareWarmup]. */
    @Inject lateinit var cloudflareWarmup: dagger.Lazy<com.haise.jiyu.source.interceptor.CloudflareWarmup>

    /** Start-up backfill seznamu kapitol importovanych Comick titulu - viz [backfillComickChapters]. */
    @Inject lateinit var comickImportManager: dagger.Lazy<com.haise.jiyu.data.tracking.ComickImportManager>

    /**
     * Líná injekce Supabase klienta: samotná konstrukce v [com.haise.jiyu.di.SupabaseModule]
     * se bezpečně přepne na `Dispatchers.Main.immediate`, pokud se poprvé zavolá z pozadí
     * (např. [com.haise.jiyu.work.SyncWorker]), takže neblokuje `Application.onCreate()` na
     * hlavním vlákně a přitom zachovává požadavek GoTrue na ProcessLifecycleObserver.
     */
    @Inject lateinit var supabaseClient: dagger.Lazy<SupabaseClient>

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            com.haise.jiyu.translate.IdleReleased.releaseAllIdle()
            com.haise.jiyu.translate.TextPatchProvider.clearActiveCache()
        }
        if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE
        ) {
            com.haise.jiyu.util.PageSlicer.clearActivePools()
        }
        if (!::sourceContentCache.isInitialized) return
        when {
            // 15 = RUNNING_CRITICAL, >= 60 = MODERATE/COMPLETE: paměť je kritická, cache pryč.
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE -> sourceContentCache.clear()
            // 10 = RUNNING_LOW, 40 = BACKGROUND: nech jen nejnovější položky.
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> sourceContentCache.trim(1)
        }
    }

    override fun onCreate() {
        com.haise.jiyu.util.StartupTrace.mark("app:onCreate-entry")
        super.onCreate()
        com.haise.jiyu.util.FriendlyErrorResolver.init(this)
        // Hilt field injection (vcetne zamerne eager supabaseClient) probehla
        // v super.onCreate - tento milnik meritkuje cenu celeho grafu.
        com.haise.jiyu.util.StartupTrace.mark("app:hilt-injected")

        // Sdílená memory a disk cache se vytvářejí líně až při prvním obrázkovém dotazu
        // (Coil ImageLoaderFactory + PageDisplayImageLoader.installLazy), aby Application.onCreate
        // neblokovalo hlavní vlákno diskem ani sestavováním celého imageHttpClient grafu.
        val sharedMemoryCache = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            MemoryCache.Builder(this)
                // 30 % (driv 20): webtoon stranka ~800x1280 px ≈ 4 MB bitmapy -
                // pri 20 % se stranky ~15-25 zpet uz vyhodily a vraceni se nahoru
                // znamenalo re-decode z disku (viditelny indikator). Vice drzene
                // pameti = "back pages zustanou nactene".
                .maxSizePercent(0.30)
                .build()
        }
        val sharedDiskCache = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            DiskCache.Builder()
                .directory(cacheDir.resolve("image_cache"))
                // 1 GB (driv 512/256): velka webtoon kapitola (~400 hi-res stranek)
                // muze mit 150-400 MB a prefetch cele kapitoly + par okolnich ji
                // protaci rychle - vraceni se zpet pak znamenalo znovu-stazeni
                // ("obrazky maji zustat nactene").
                .maxSizeBytes(1024L * 1024 * 1024)
                .build()
        }

        fun buildImageLoader(client: okhttp3.OkHttpClient) = ImageLoader.Builder(this)
            .memoryCache { sharedMemoryCache.value }
            .diskCache { sharedDiskCache.value }
            .okHttpClient(client)
            .crossfade(true)
            .respectCacheHeaders(false)
            .components {
                add(coil.decode.ImageDecoderDecoder.Factory())
                add(com.haise.jiyu.util.CbzPageFetcher.Factory(this@JiyuApp))
                add(com.haise.jiyu.util.CbzPageFetcher.StringFactory(this@JiyuApp))
                add(com.haise.jiyu.util.LocalFileMapper())
                add(MangaPlusImageFetcher.Factory(client))
                // Stránky zdrojů s líným resolvováním (MangaHome, FanFox...) -
                // jejich Page.url není obrázek, resolvuje se přes getImageUrl.
                // Líný provider zabrání sestavení MangaRepository + 231 zdrojů při prvním coveru.
                add(com.haise.jiyu.source.LazyPageFetcher.Factory(client) { mangaRepository.get() })
                // Řezy extrémně vysokých stránek (>8192 px) - dekódují se přes
                // BitmapRegionDecoder per-řez, celá bitmapa se nikdy nematerializuje
                // (OOM + GPU texture limit - viz PageSlicer).
                add(com.haise.jiyu.source.PageSliceFetcher.Factory { pageSlicer.get() })
            }
            .build()

        Coil.setImageLoader(coil.ImageLoaderFactory { buildImageLoader(imageHttpClient.get()) })
        // Display loader: vlastni OkHttp Dispatcher, aby zobrazovaci request stranky
        // nikdy necekal ve fronte za prefetch requesty stejneho hostitele (viz
        // PageDisplayImageLoader). Klient sdili connection pool i interceptory.
        com.haise.jiyu.util.PageDisplayImageLoader.installLazy {
            val displayClient = imageHttpClient.get().newBuilder()
                .dispatcher(okhttp3.Dispatcher().apply {
                    maxRequests = 32
                    maxRequestsPerHost = 8
                })
                .build()
            buildImageLoader(displayClient)
        }
        com.haise.jiyu.util.StartupTrace.mark("app:coil-ready")

        proxyRepository.bind(appScope)

        // Úsporný režim obrázků: interceptor čte jen volatile příznak, nastavení ho sem přenáší.
        appScope.launch {
            settings.imageProxyEnabled.collect { imageProxyConfig.enabled = it }
        }

        // DNS-over-HTTPS přepínač - stejný vzor jako imageProxyConfig výš.
        appScope.launch {
            settings.dnsOverHttpsEnabled.collect { dohConfig.enabled = it }
        }

        // App Lock: pozorujeme ProcessLifecycleOwner místo Activity.onPause/onStop, aby
        // BiometricPrompt, systémové dialogy oprávnění ani rotace nespouštěly falešné zamčení.
        appScope.launch { appLockManager.initializeIfNeeded() }
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : androidx.lifecycle.DefaultLifecycleObserver {
                override fun onStop(owner: androidx.lifecycle.LifecycleOwner) {
                    appLockManager.onAppBackgrounded()
                }

                override fun onStart(owner: androidx.lifecycle.LifecycleOwner) {
                    appScope.launch { appLockManager.onAppForegrounded() }
                }
            }
        )

        createNotificationChannel()
        scheduleChapterUpdates()
        initFirebase()
        resumeBackgroundSyncIfSignedIn()
        // Cloudflare warm-up: na pozadi si pred-resi vyzvy CF webu, na ktere uzivatel uz narazil
        // (jen tichy detached WebView, nikdy dialog). Bez nej by prvni
        // request na CF zdroj stal ~5-18 s a hromadne operace (globalni hledani, stahovani)
        // na CF hostech vzdycky selhaly. Záměrně MIMO startup frontu a hned v t=0: warmup je
        // už sám navržen šetrně ke startu (interních 8s delay, sérioví hosté s 2s rozestupy)
        // a start() registruje kolektor kicků z interceptoru
        // (SharedFlow replay=0 — pozdější start by kicky z prvních sekund ztratil) i network
        // callback pro revalidaci clearance. Odložení by přineslo jen pár sekund navíc proti
        // ztrátě této registrace.
        // Cloudflare warm-up startujeme na background dispatcheru, aby jeho DI graf
        // (probeClient + CloudflareInterceptor) neblokoval hlavní vlákno v onCreate.
        appScope.launch { cloudflareWarmup.get().start() }

        // JIYU-104: tezsi startovni prace se NESPOUSTI v t=0 naraz - konkurovala by prvni
        // kompozici a prvnimu scrollu UI o CPU, disk, sit i DB zamky. Fronta se otevre az
        // po prvni zobrazene aktivite (s grace prodlevou) a ulohy běži sériově: levne
        // uklidy prvni, sitove a DB skeny pak, tezky backfill posledni. Proces bez UI
        // (background start) frontu otevre sam fallbackem - prace se nikdy neztrati.
        // Tezky Comick backfill je v poradi posledni: metadata importu pockaji, zatimco
        // levne uklidy (cache, stuck downloads) a canonical repair doběhnou rychle pred nim.
        val q = startupTaskQueue
        q.schedule(listOf(
            com.haise.jiyu.util.StartupTaskQueue.StartupTask("evictCache") { evictOldTranslationCache() },
            com.haise.jiyu.util.StartupTaskQueue.StartupTask("resetStuckDownloads") { resetStuckDownloads() },
            com.haise.jiyu.util.StartupTaskQueue.StartupTask("repairCanonical") {
                mangaRepository.get().repairCanonicalIntegrity()
            },
            com.haise.jiyu.util.StartupTaskQueue.StartupTask("comickBackfill") { backfillComickChapters() },
        ))
        // Signal "UI je zobrazeno" pro frontu: prvni resume jakekoli aktivity.
        registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: android.app.Activity) {
                q.onUiReady()
                unregisterActivityLifecycleCallbacks(this)
            }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
            override fun onActivityStarted(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivityStopped(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
        com.haise.jiyu.util.StartupTrace.mark("app:onCreate-done")
    }

    /**
     * Startovni Comick pull: (1) pullLibrarySync pretahne remote status/rating/progress
     * na navazane tituly (jen v sync mode pull/twoway), (2) backfillMissingChapterLists
     * dotahne seznamy kapitol titulum, co je nemaji - starsi importy je nechaly bez
     * kapitol, takze Seznam neukazoval pocet a progress se preskocil. Obe best-effort;
     * kdyz uz je vse naplnene, je to no-op.
     */
    private suspend fun backfillComickChapters() {
        val importer = comickImportManager.get()
        try {
            importer.pullLibrarySync()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("comick:pullSync")
        }
        try {
            importer.backfillMissingChapterLists()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("comick:backfillMissingChapters")
        }
    }

    /**
     * Crashlytics + Analytics — jede jen pokud existuje app/google-services.json
     * (BuildConfig.FIREBASE_ENABLED se nastavuje v gradle podle přítomnosti souboru).
     * V debug buildu sbírání crashů vypínáme, ať si nezanášíme dashboard testovacím haraburdím.
     *
     * Od 2026-08-02 navíc rozhoduje SOUHLAS uživatele (viz [SettingsKeys.CRASH_REPORTING]).
     * Do té doby se v každém release buildu sbíralo natvrdo a bez ptaní; ze všeho, co z appky
     * odchází, je tohle jediná věc, kterou si uživatel nevyžádal a nic mu nepřináší.
     *
     * Sbírání se zapíná/vypíná ZA BĚHU podle toho, jak uživatel přepínač v Nastavení mění -
     * proto se stav sleduje, ne čte jednorázově při startu. Výchozí hodnota je false, takže
     * než dorazí první hodnota z DataStore, nic se neodesílá.
     */
    // Jeden sdileny scope pro vsechny pomocne corutiny aplikace - drive se pro kazdy
    // bind/collect vytvarel zvlastni throwaway CoroutineScope+SupervisorJob (audit).
    // Zije cely proces appky (aktivity v nem nebezi, takze cancel neni potreba).
    private val appScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private fun initFirebase() {
        if (!BuildConfig.FIREBASE_ENABLED) return

        appScope.launch {
            settings.crashReporting.collect { consented ->
                val enabled = consented && !BuildConfig.DEBUG
                Firebase.crashlytics.setCrashlyticsCollectionEnabled(enabled)
                Firebase.analytics.setAnalyticsCollectionEnabled(enabled)
            }
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_chapters_name), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = getString(R.string.notification_channel_chapters_desc)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_DOWNLOADS, getString(R.string.notification_channel_downloads_name), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.notification_channel_downloads_desc)
            }
        )
    }

    private suspend fun evictOldTranslationCache() {
        run {
            val cutoff = System.currentTimeMillis() - 30L * 24 * 3600 * 1000
            translatedPageDao.get().deleteOlderThan(cutoff)
            // Novely se dřív neuklízely vůbec - byly jediná část cache, která rostla donekonečna.
            translatedNovelDao.get().deleteOlderThan(cutoff)
            // Stejný důvod, jiná tabulka: procházení vkládá mangu do databáze a nic ji nikdy
            // nemazalo, takže rostla z každého otevřeného detailu. Viz [deleteBrowsedManga] -
            // maže jen to, co uživatel prokazatelně nechtěl (není v knihovně, nečetl ji,
            // nezařadil, nestáhl).
            runCatchingCancellable { database.get().deleteBrowsedManga(keepIds = settings.pendingRemovedMangaIds.first()) }
                .onFailure { it.report("db:evictBrowsedManga") }
        }
    }

    /** JIYU-104: serializovaná fronta odložených startovních úloh - viz [com.haise.jiyu.util.StartupTaskQueue]. */
    private val startupTaskQueue by lazy { com.haise.jiyu.util.StartupTaskQueue(appScope) }

    /**
     * Pokud appka spadla nebo byla zabita uprostřed stahování, kapitoly zůstanou navždy
     * ve stavu QUEUED/DOWNLOADING - nic je jinak nevrací zpět a uživatel je vidí jako
     * "stahuje se" bez jakéhokoli postupu. Kapitoly, jejichž práci WorkManager pořád drží (přežívá restart
     * procesu), se nechávají být - doběhnou samy. Jen resetuje DB stav zpět na NOT_DOWNLOADED;
     * nemaže žádné soubory ani neřeší per-soubor stav (na rozdíl od
     * [com.haise.jiyu.data.db.ChapterDao.resetDownloadForChapter], což je jiný, souborově
     * uvědomělý mechanismus používaný jinde).
     */
    private suspend fun resetStuckDownloads() {
        val repo = mangaRepository.get()
        runCatchingCancellable { repo.reconcilePendingDownloadCleanups() }
            .onFailure { it.report("storage:reconcilePendingCleanups") }
        // Pozastavená fronta práci mít nemá - čeká na "Pokračovat" ve Správci stahování.
        val queue = downloadQueue.get()
        if (queue.isPaused()) return
        repo.resetOrphanedDownloads(queue.liveChapterIds())
    }

    /**
     * `AccountViewModel.scheduleBackgroundSync()` se dřív volalo JEN jednou, hned po
     * úspěšném přihlášení - reinstall appky nebo vymazání dat (smazaná WorkManager DB, ale
     * uživatel zůstal přihlášený přes perzistentní token) tak periodickou synchronizaci
     * navždy ztratilo, dokud by se uživatel ručně neodhlásil a nepřihlásil znovu (appka
     * nemá BOOT_COMPLETED receiver, viz audit nález). `enqueueUniquePeriodicWork` s `KEEP`
     * politikou (uvnitř [SyncScheduler]) je bezpečné volat na každém startu - u už
     * naplánované práce je no-op, stejný vzor jako [scheduleChapterUpdates].
     */
    private fun resumeBackgroundSyncIfSignedIn() {
        if (authRepository.currentUserId() != null) {
            com.haise.jiyu.work.SyncScheduler.schedule(this)
        }
    }

    private fun scheduleChapterUpdates() {
        // KEEP: už naplánovaná práce (s intervalem z nastavení) se nemění; uložený interval se použije
        // jen tam, kde plán chybí (čerstvá instalace, smazaná WorkManager DB) - dřív tam byla natvrdo 12 h.
        appScope.launch {
            val hours = runCatchingCancellable { settings.updateIntervalHours.first() }.getOrDefault(ChapterUpdateScheduler.DEFAULT_INTERVAL_HOURS)
            ChapterUpdateScheduler.schedule(this@JiyuApp, hours.coerceAtLeast(1L))
            // JIYU-108: casty beh pro aktivne ctene tituly - KEEP, periodika je fixni
            // (uzivatelsky interval se uplatni az v adaptivni skip logice workera).
            ChapterUpdateScheduler.schedulePriority(this@JiyuApp)
        }
    }
}
