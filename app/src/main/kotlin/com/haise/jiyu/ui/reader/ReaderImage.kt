package com.haise.jiyu.ui.reader

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.request.ImageRequest
import coil.transform.Transformation
import coil.transition.Transition
import com.airbnb.lottie.compose.LottieAnimation
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.LottieConstants
import com.airbnb.lottie.compose.animateLottieCompositionAsState
import com.airbnb.lottie.compose.rememberLottieComposition
import com.haise.jiyu.R
import com.haise.jiyu.source.SourceRateLimitedException
import com.haise.jiyu.source.interceptor.SlowdownInterceptor
import com.haise.jiyu.util.ScrambledImageUrl
import compose.icons.TablerIcons
import compose.icons.tablericons.AlertCircle

/**
 * Indikátor načítání konkrétně pro stránky čtečky - Lottie animace (viz
 * res/raw/reader_page_loading.json) místo obecného
 * [com.haise.jiyu.ui.components.JiyuLoadingIndicator].
 */
@Composable
internal fun ReaderPageLoadingIndicator(
    modifier: Modifier = Modifier,
    isPlaying: Boolean = true,
) {
    val composition by rememberLottieComposition(LottieCompositionSpec.RawRes(R.raw.reader_page_loading))
    val progress by animateLottieCompositionAsState(
        composition = composition,
        isPlaying = isPlaying,
        iterations = LottieConstants.IterateForever,
    )
    LottieAnimation(
        composition = composition,
        progress = { progress },
        modifier = modifier.size(36.dp),
    )
}

/**
 * Sdílené mezi [RetryableAsyncImage] (hlavní zobrazovací cesta) a preload/"uložit do galerie"
 * (`ReaderContent.kt`, `ReaderPager.kt`) - stejný Referer a descramble transformace na VŠECH
 * místech. Bez tohohle preload stahoval stránku ZNOVU pod jiným cache klíčem (Referer je
 * součástí OkHttp cache klíče) a "uložit do galerie" uložilo nečitelný obrázek na zdrojích
 * s dlaždicovým scramblingem (viz [ScrambledImageUrl]) - nahlášeno v auditu.
 */
internal fun buildPageImageRequest(
    context: android.content.Context,
    url: String,
    referer: String? = null,
    cropBorders: Boolean = false,
    disableCrossfade: Boolean = false,
    priority: Boolean = false,
): ImageRequest {
    val scramble = ScrambledImageUrl.parse(url)
    val transforms = buildList<Transformation> {
        if (cropBorders) add(CropBordersTransformation(url))
        scramble?.let { add(TileDescrambleTransformation(it.grid, it.seed)) }
    }
    return ImageRequest.Builder(context)
        .data(url)
        .apply { if (transforms.isNotEmpty()) transformations(transforms) }
        .apply { if (disableCrossfade) transitionFactory(Transition.Factory.NONE) }
        .apply { if (!referer.isNullOrBlank()) addHeader("Referer", referer) }
        // Interaktivni zobrazeni: pri zpomalenem hostiteli (429) preskoci prefetch
        // frontu - hlavicku cte a pred odeslanim odstrani SlowdownInterceptor.
        .apply { if (priority) addHeader(SlowdownInterceptor.HEADER_PRIORITY, "1") }
        .build()
}

// ── Stránka s možností opětovného načtení při selhání ────────────────────────

/**
 * Kolik automatických opakování stránka/řez dostane podle typu chyby. HTTP 429
 * ([SourceRateLimitedException]) je z principu přechodný stav - zdroj si sám řekl,
 * kdy máme přijít znovu - takže dostane víc pokusů než obyčejná síťová chyba.
 */
internal fun pageAutoRetryCount(error: Throwable?): Int = when (error) {
    is SourceRateLimitedException -> 3
    // Zaseknutý request (watchdog) - stall se po zrušení typicky rozpadne,
    // takže jeden pokus navíc oproti obyčejné síťové chybě.
    is PageLoadTimeoutException -> 2
    else -> 1
}

/**
 * Watchdog strop jednoho image requestu - stránka, co do této doby nenahlásila
 * Success/Error, skoro určitě visí na mrtvém spojení nebo frontě hostitele
 * (OkHttp ji povolí držet až ~callTimeout ≈ 2,5 min - uživatel to vidí jako
 * věčný spinner nebo černou díru a restartuje appku). Překročení se přehodí do
 * error/auto-retry cesty - request se zruší a zkusí se znovu, stejný trik jako
 * ruční "Zkusit znovu", jen automaticky.
 */
internal const val PAGE_LOAD_WATCHDOG_MS = 45_000L

/** Sentinel pro "request nedoběhl do [PAGE_LOAD_WATCHDOG_MS]" - rozlišuje watchdog od síťové chyby v retry politice. */
internal class PageLoadTimeoutException : Exception("Načtení stránky vypršelo")

/**
 * Prodleva před automatickým opakováním. U 429 respektuje `Retry-After` ze serveru
 * (a drží aspoň [RATE_LIMIT_MIN_DELAY_MS] - hlavička často chybí nebo je "1s" i když
 * limit trvá déle) a s každým pokusem [attempt] odstup zdvojnásobí (4 s -> 8 s -> 16 s)
 * - audit comicknew: plošné 4 s retry dopadly do stále aktivního limitu a jen ho
 * prodloužily. Běžné chyby čekají pevných 1,5 s.
 */
internal fun pageAutoRetryDelayMs(error: Throwable?, attempt: Int = 0): Long {
    val retryAfter = (error as? SourceRateLimitedException)?.retryAfterMs ?: 0L
    return if (error is SourceRateLimitedException) {
        maxOf(retryAfter, RATE_LIMIT_MIN_DELAY_MS shl attempt)
    } else {
        AUTO_RETRY_DELAY_MS
    }
}

private const val AUTO_RETRY_DELAY_MS = 1_500L
/** Minimální odstup po HTTP 429 - sdílený i prefetch smyčkou (ReaderViewModel.startChapterPrefetch). */
internal const val RATE_LIMIT_MIN_DELAY_MS = 4_000L


@Composable
fun RetryableAsyncImage(
    url: String,
    contentDescription: String?,
    contentScale: ContentScale,
    modifier: Modifier = Modifier,
    imageModifier: Modifier = Modifier.fillMaxSize(),
    cropBorders: Boolean = false,
    // Skutečná (intrinsic) velikost bitmapy v px - viz [imageDisplayRect]. Bez tohohle by
    // overlay neznal rozdíl mezi rozměrem tohohle Boxu (často fillMaxSize přes celou
    // obrazovku) a skutečně vykresleným obrázkem (letterbox mezery u contentScale jiného
    // než FillBounds), a pozice bublin by driftovaly tím víc, čím dál od okraje stránky.
    onImageSize: ((Size) -> Unit)? = null,
    // Curl čtečky (viz MangaPageCurlReader) zamrazí stránku do bitmapy pro ohýbání JEDNOU, hned
    // jak zná seznam stránek - ne až po dokončení Coilu (síť/dekódování/rozskládání dlaždic přes
    // ScrambledImageUrl níž). Bez tohohle callbacku se tak do zamrazené bitmapy nenávratně "vypálil"
    // buď prázdný/bílý placeholder (obrázek ještě nenačtený), nebo ROZSYPANÉ dlaždice (transformace
    // ScrambledImageUrl ještě neproběhla) - nahlášeno jako "tmavé čáry/kostičky" na KAŽDÉM stylu
    // otáčení, protože všechny sdílí stejné zamrazení bitmapy před ohybem.
    onLoadedChange: ((Boolean) -> Unit)? = null,
    // Curl čtečky zamrazí stránku do bitmapy HNED, jak Coil nahlásí Success - ale globální
    // ImageLoader (viz JiyuApp) má crossfade(true), takže "Success" jen znamená DOKONČENÉ
    // DEKÓDOVÁNÍ, ne že je obrázek na plátně už na 100% neprůhlednosti (prolínací animace
    // pak ještě ~200ms běží). Zamrazená bitmapa tak občas zachytila obrázek uprostřed
    // prolnutí - vybledlý/průsvitný, s "dírou" tam, kde ještě prolnutí sotva začalo (nahlášeno
    // jako "tmavé čáry/kostičky/bílé díry", měnící se podle strany tažení = podle toho, která
    // část stránky se zrovna zamrazovala). Curl čtečky proto crossfade pro svoje 3 rasterizované
    // vrstvy (aktuální/další/předchozí) vypínají - tam se prolnutí stejně nikdy nestihne ani
    // uvidět (2 ze 3 vrstev navíc vůbec nejsou na obrazovce, jen se rasterizují).
    disableCrossfade: Boolean = false,
    // Domovska URL zdroje (viz MangaRepository.sourceHomepage) - posila se jako Referer
    // hlavicka. Rada webu ma na obrazkovem CDN hotlink-protection (kontroluje, ze Referer
    // sedi na jejich vlastni domenu) - appka dosud stahovala obrazky stranek uplne bez
    // Refereru, coz se u takovych zdroju projevovalo jako cerne/nenactene stranky.
    referer: String? = null,
    // Zavolá se JEDNOU, když stránka vyčerpá všechny automatické retry a skončí
    // v trvalém error stavu (error chip s "Zkusit znovu"). Čtečka tím zkusí
    // doplnit stránku z jiného zdroje (viz ReaderViewModel.onPagePermanentlyFailed).
    onPermanentFailure: (() -> Unit)? = null,
    // Pozastaví nekonečnou Lottie animaci u předkomponovaných stránek mimo viewport (READER-07).
    animateLoading: Boolean = true,
    // Pure render-only color filter (never affects OCR/translation/cache files).
    colorFilter: androidx.compose.ui.graphics.ColorFilter? = null,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var retryTrigger by remember(url) { mutableStateOf(0) }
    var isError by remember(url) { mutableStateOf(false) }
    var errorCause by remember(url) { mutableStateOf<Throwable?>(null) }
    // Vychozi true - Coil nahlasi prvni AsyncImagePainter.State (Loading) az po prvni
    // kompozici, takze bez tohohle by na jeden frame blysklo uplne prazdne misto, nez
    // se stav vubec nastavi. Bez indikatoru vubec appka vypadala, jako by se stranka,
    // co jeste neni stazena/nacte se pomalu, do seznamu vubec nedostala (nahlaseno
    // uzivatelem) - misto toho tu ted zustane viditelne misto se spinnerem, dokud
    // AsyncImage nenahlasi Success/Error.
    var isLoading by remember(url) { mutableStateOf(true) }

    // Automatické opakování po chybě - počet a prodleva závisí na typu chyby
    // (429/rate-limit čeká na Retry-After a zkouší víc, běžné chyby jednou po 1,5 s -
    // viz pageAutoRetryCount/pageAutoRetryDelayMs). Trvalá chyba se po vyčerpání
    // pokusů ukáže s tlačítkem "Zkusit znovu".
    var autoRetries by remember(url) { mutableStateOf(0) }
    // Watchdog na zaseknutý request - viz PAGE_LOAD_WATCHDOG_MS. Bez něj Loading
    // stav visel do limitu OkHttp klienta (~2,5 min) jako věčný spinner; "za ní
    // je vše načtené, jen tahle jedna se točí" (nahlášeno). Přehození do error
    // stavu nechává existující auto-retry smyčku request zrušit a zkusit znovu.
    // `retryTrigger` je součástí klíče - každý nový pokus hodinky re-armuje.
    LaunchedEffect(isLoading, retryTrigger) {
        if (!isLoading) return@LaunchedEffect
        kotlinx.coroutines.delay(PAGE_LOAD_WATCHDOG_MS)
        if (isLoading) {
            errorCause = PageLoadTimeoutException()
            isError = true
        }
    }
    LaunchedEffect(isError) {
        // autoRetries se navyšuje až PO delay - jinak by podmínka error UI
        // (autoRetries >= max) blýskla během čekání na opakovaný pokus.
        if (isError && autoRetries < pageAutoRetryCount(errorCause)) {
            kotlinx.coroutines.delay(pageAutoRetryDelayMs(errorCause, autoRetries))
            autoRetries++
            isError = false
            retryTrigger++
        }
    }
    // Trvalé selhání po vyčerpání retry - nahoru se signalizuje jen přechod do
    // finálního stavu (ruční "Zkusit znovu" ho může vyvolat znovu po dalším
    // nezdařeném cyklu, což je správně - donor URL se mezitím mohla objevit).
    val permanentlyFailed = isError && autoRetries >= pageAutoRetryCount(errorCause)
    LaunchedEffect(permanentlyFailed) {
        if (permanentlyFailed) onPermanentFailure?.invoke()
    }

    Box(modifier = modifier) {
        val request = remember(url, retryTrigger, cropBorders, disableCrossfade, referer) {
            // priority=true pro prvni pokus - stránka pod prstem nesmí čekat za prefetch
            // frontou (SlowdownInterceptor.HEADER_PRIORITY). OPAKOVANÉ pokusy po chybě
            // jdou bez priority: do hostitele, co právě vrací 429, se neléze před frontou
            // (okamžitý pokus jen přidal další 429 a re-armoval zpomalovací okno - audit
            // comicknew), správně si počkají na svůj slot jako prefetch.
            buildPageImageRequest(
                context, url, referer, cropBorders, disableCrossfade,
                priority = autoRetries == 0,
            )
        }
        AsyncImage(
            model = request,
            // Display loader s vlastnim OkHttp dispatcherem - viditelna stranka nesmi
            // cekat ve fronte za prefetch requesty stejneho hostitele (hlaseny bug:
            // "naucita se donekonecna, scroll pryc/zpet ji spravi" = queue starvation).
            imageLoader = com.haise.jiyu.util.PageDisplayImageLoader.get(context),
            contentDescription = contentDescription,
            contentScale = contentScale,
            colorFilter = colorFilter,
            modifier = imageModifier,
            onState = { state ->
                // Success s painterem bez rozměrů = "načteno", ale k vykreslení není
                // nic (poškozený/prázdný drawable). Bez stráží by stránka zůstala
                // tiše černá díra - žádný spinner (isLoading=false), žádná chyba,
                // žádné tlačítko (nahlášeno: "page se nenačte a musím restartovat").
                // Posíláme ji do stejné error/auto-retry cesty jako skutečnou chybu.
                val badSuccess = state is AsyncImagePainter.State.Success &&
                    state.painter.intrinsicSize.let { !it.isSpecified || it.width <= 0f || it.height <= 0f }
                isError = state is AsyncImagePainter.State.Error || badSuccess
                errorCause = when {
                    state is AsyncImagePainter.State.Error -> state.result.throwable
                    badSuccess -> null
                    else -> errorCause
                }
                isLoading = state is AsyncImagePainter.State.Loading || state is AsyncImagePainter.State.Empty
                if (state is AsyncImagePainter.State.Success) {
                    val painterSize = state.painter.intrinsicSize
                    if (painterSize.isSpecified && painterSize.width > 0f && painterSize.height > 0f) {
                        onImageSize?.invoke(painterSize)
                    }
                }
                // badSuccess hlásí false - webtoon stránka jinak přepne na
                // fillMaxWidth a zhroutí se na 0px (viz WebtoonPage.pageModifier),
                // curl čtečka by zamrzla prázdnou bitmapu (viz MangaPageCurlReader).
                onLoadedChange?.invoke(state is AsyncImagePainter.State.Success && !badSuccess)
            },
        )
        // Během čekání na automatický retry (isError=true, pokusy ještě nevyčerpány)
        // taky držet indikátor - jinak byla stránka po dobu prodlevy jen černá díra
        // (nahlášeno: "page je černá, za ní vše načtené").
        if ((isLoading && !isError) || (isError && autoRetries < pageAutoRetryCount(errorCause))) {
            Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                ReaderPageLoadingIndicator(isPlaying = animateLoading)
            }
        }
        // Během automatického opakování (viz výše) se chyba neukazuje, ať stránka neblikne s tlačítkem.
        if (isError && autoRetries >= pageAutoRetryCount(errorCause)) {
            Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(TablerIcons.AlertCircle, contentDescription = null, tint = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(32.dp))
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.reader_page_load_failed), color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                    // autoRetries = 0: bez resetu by selhavsi rucni pokus zustal na maxu a
                    // dalsi chyba by ukazala error UI rovnou bez auto-retry cyklu (audit
                    // RD-14; WebtoonPageSlice to dela spravne, tady to chybelo).
                    OutlinedButton(onClick = { autoRetries = 0; isError = false; retryTrigger++ }) {
                        Text(stringResource(R.string.common_retry))
                    }
                }
            }
        }
    }
}
