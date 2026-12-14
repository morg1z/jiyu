package com.haise.jiyu.translate

/**
 * Čistá (bez Androidu/Compose) rozhodovací politika chování SFX a art-textu (JIYU-94).
 *
 * Sdílený jediný zdroj pravdy mezi překladovou pipeline ([TranslateRepository],
 * [GeminiTranslateClient], [TranslationMerge], [TranslationSafetyGate]), plánováním
 * záplat ([patchPlan], [TextPatchProvider]), diagnostikou ([TranslationDiagnostics],
 * [bubbleSkipReason]) a renderem ([com.haise.jiyu.ui.reader.BubbleOverlayLayer]), aby
 * žádná vrstva nemohla rozhodovat jinak než ostatní.
 */

/**
 * Uživatelská volba pro zvukové efekty (SFX — citoslovce a onomatopoia jako „BOOM“,
 * „WHOOSH“, „GULP“, „ドドド“, „DADUN“).
 *
 * Vodoznaky, čísla stránek, čistá interpunkce, OCR útržky a husté TOC stránky mají
 * [SfxKind.DECORATIVE_NOISE] a zůstávají v originále VŽDY bez ohledu na tuhle volbu.
 */
enum class SfxTranslationMode(val key: String) {
    /** Výchozí (současné chování): SFX se neposílá LLM, zůstává v originále a nepočítá se jako neúspěch. */
    KEEP_ORIGINAL("keep"),

    /** Skutečný SFX se přeloží a zobrazí jako kompaktní poznámka u originálu (kresba zůstane netknutá). */
    ANNOTATE("annotate"),

    /**
     * Skutečný SFX se přeloží a vykreslí v obraze (v bublině nebo přes přesnou inpaint záplatu);
     * pokud záplata na pestré kresbě selže, bezpečně spadne na poznámku u originálu, nikdy
     * nemaluje jednolitou placku přes kresbu.
     */
    TRANSLATE("translate");

    /** Zda pipeline posílá skutečné zvukové efekty ([SfxKind.SOUND_EFFECT]) do překladu. */
    val translatesSfx: Boolean get() = this != KEEP_ORIGINAL

    companion object {
        val DEFAULT: SfxTranslationMode = KEEP_ORIGINAL

        fun fromKey(key: String?): SfxTranslationMode =
            entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

/**
 * Uživatelská volba pro významový text psaný přímo v kresbě a ručně kreslené nápisy
 * (`shape == null && !bgUniform && recoveredShape == null` — cedule, názvy technik,
 * titulkové captiony malované přímo přes scénu bez obrysu bubliny).
 *
 * Dekorativní/logo echo ([TranslatedBlock.isArtText], např. „Vagakond“ → „Vagabond“)
 * zůstává v originále VŽDY — rozlišení významu a dekorace se nemění.
 */
enum class ArtTextTranslationMode(val key: String) {
    /** Ponechat nápisy přímo v kresbě v originále — žádné překreslování ani poznámky. */
    KEEP_ORIGINAL("keep"),

    /** Ponechat originální nápis nedotčený (bez záplaty) a zobrazit překlad jako poznámku vedle něj. */
    ANNOTATE("annotate"),

    /**
     * Výchozí (zachovává současné chování pro významový lettering na kresbě): přeložit v obraze
     * výhradně přes přesnou záplatu pozadí ([TextPatchProvider]); bez čisté záplaty se nikdy
     * nemaluje pevná placka přes malbu.
     */
    TRANSLATE("translate");

    companion object {
        val DEFAULT: ArtTextTranslationMode = TRANSLATE

        fun fromKey(key: String?): ArtTextTranslationMode =
            entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

/**
 * Rozlišení příčiny, proč [BubbleClassifier] označil blok jako `isSfx = true`.
 * Odděluje přeložitelné zvukové efekty od technického/dekorativního šumu, který nemá
 * žádný překladatelný význam ani když uživatel zapne překlad SFX.
 */
enum class SfxKind {
    /** Běžný obsahový blok (dialog, vyprávění, systémové okno, nápis v kresbě). */
    NONE,

    /** Skutečný zvukový efekt / onomatopoie / vokalizace s překladatelným významem. */
    SOUND_EFFECT,

    /** Vodoznak, číslo stránky, čistá interpunkce, OCR útržek, nebo hustá seznamová stránka (TOC). */
    DECORATIVE_NOISE,
}

/**
 * Má tenhle klasifikovaný blok jít do překladového modelu?
 *
 * - Běžné bloky (`!isSfx`): vždy ano.
 * - Skutečné SFX (`isSfx && sfxKind == SOUND_EFFECT`): jen když uživatel zapnul překlad nebo
 *   poznámku SFX ([translateSfx]).
 * - Dekorativní šum / vodoznak / TOC (`DECORATIVE_NOISE`): NIKDY.
 */
internal fun shouldTranslateBubble(bubble: ClassifiedBubble, translateSfx: Boolean): Boolean =
    !bubble.isSfx || (translateSfx && bubble.sfxKind == SfxKind.SOUND_EFFECT)

internal fun shouldTranslateBubble(bubble: ClassifiedBubble, sfxMode: SfxTranslationMode): Boolean =
    shouldTranslateBubble(bubble, sfxMode.translatesSfx)

/**
 * Záměrně nepřeložený SFX blok (režim [SfxTranslationMode.KEEP_ORIGINAL], dekorativní
 * šum/vodoznak, nebo starý cache záznam bez přeloženého SFX). Takový blok se nikdy
 * nezapočítává do počtu přeložených ani neúspěšných replik a nevyvolává opravný retry.
 */
internal fun TranslatedBlock.isPreservedSfx(): Boolean = isSfx && !sfxTranslated

/**
 * Má se tenhle přeložený blok započítat do statistik překladu (celkem / přeloženo /
 * neúspěšně přeloženo)?
 *
 * - Záměrně nepřeložený SFX ([isPreservedSfx]) se NIKDY nepočítá jako replika ani neúspěch.
 * - Přeložený SFX (`isSfx && sfxTranslated`) se započítává normálně — úspěch do přeložených,
 *   selhání (`isUntranslated`) do neúspěšných.
 */
internal fun TranslatedBlock.countsTowardTranslationStats(): Boolean = !isPreservedSfx()

/**
 * Konečný verdikt, jak má renderer vykreslit jeden blok - sdíleno mezi
 * [com.haise.jiyu.ui.reader.BubbleOverlayLayer] a [TranslationDiagnostics.recordRender].
 */
sealed interface BlockRenderDecision {
    /** Krycí výplň/záplata poraženého fragmentu přešité webtoon bubliny (bez textu). */
    data object SeamCover : BlockRenderDecision

    /** Vykreslit přeložený text přímo na místě (bublina s obrysem nebo bezpečná záplata). */
    data object RenderInPlace : BlockRenderDecision

    /**
     * Ponechat originál nedotčený a vykreslit kompaktní, nepřekrývající poznámku s překladem
     * vedle bloku (režim ANNOTATE, případně bezpečný fallback pro SFX při selhání záplaty).
     */
    data object RenderAnnotation : BlockRenderDecision

    /** Nevykreslovat nic — nechat prosvítat originál ([reason] sdílen s [bubbleSkipReason]). */
    data class Skip(val reason: String) : BlockRenderDecision
}

/**
 * Určí způsob vykreslení jednoho [TranslatedBlock] podle uživatelských voleb [sfxMode]
 * a [artTextMode] a aktuálního stavu render-time oprav (obnova obrysu / inpaint záplata).
 *
 * Pravidla ochrany kresby:
 *  - Dekorativní echo (`isArtText`, např. „Vagakond“ → „Vagabond“) se přeskočí VŽDY.
 *  - Překlad na pestrém pozadí bez obrysu bubliny se NIKDY nekreslí pevnou plackou:
 *    buď má čistou inpaint záplatu ([hasPatch]), nebo se v režimu poznámky/fallbacku
 *    zobrazí jako nepřekrývající štítek ([BlockRenderDecision.RenderAnnotation]), nebo
 *    se přeskočí (`art_lettering`).
 *  - [awaitingRecoveryCheck] brání probliknutí poznámky u skutečné bubliny, než doběhne
 *    render-time obnova jejího obrysu (`recoverBubble`).
 */
internal fun decideBlockPresentation(
    block: TranslatedBlock,
    sfxMode: SfxTranslationMode = SfxTranslationMode.DEFAULT,
    artTextMode: ArtTextTranslationMode = ArtTextTranslationMode.DEFAULT,
    hasRecoveredShape: Boolean = false,
    hasPatch: Boolean = false,
    patchAttemptFailed: Boolean = false,
    awaitingRecoveryCheck: Boolean = false,
): BlockRenderDecision {
    if (block.seamCover) return BlockRenderDecision.SeamCover

    val hasLetters = hasTranslatableLetters(block.displayText)
    val leaked = hasLeakedToken(block.displayText)
    val isArtLettering = block.shape == null && !block.bgUniform && !hasRecoveredShape

    // ── 1) Zvukové efekty (SFX) ──────────────────────────────────────────────
    if (block.isSfx) {
        if (sfxMode == SfxTranslationMode.KEEP_ORIGINAL || !block.sfxTranslated) {
            return BlockRenderDecision.Skip("sfx")
        }
        if (leaked) return BlockRenderDecision.Skip("leaked_token")
        if (block.isUntranslated) return BlockRenderDecision.Skip("untranslated")
        if (!hasLetters) return BlockRenderDecision.Skip("no_letters")

        return when (sfxMode) {
            SfxTranslationMode.KEEP_ORIGINAL -> BlockRenderDecision.Skip("sfx")
            SfxTranslationMode.ANNOTATE -> BlockRenderDecision.RenderAnnotation
            SfxTranslationMode.TRANSLATE -> when {
                !isArtLettering -> BlockRenderDecision.RenderInPlace
                hasPatch -> BlockRenderDecision.RenderInPlace
                // Záplata na pestré kresbě po doběhnutí výpočtu nešla postavit (příliš
                // velká / degenerovaná) - místo placky přes kresbu nebo úplného zmizení
                // zobrazíme nepřekrývající poznámku u originálu.
                patchAttemptFailed -> BlockRenderDecision.RenderAnnotation
                else -> BlockRenderDecision.Skip("art_lettering")
            }
        }
    }

    // ── 2) Dekorativní logo/titul echo (rozlišení význam vs. dekorace) ───────
    if (block.isArtText) return BlockRenderDecision.Skip("art_text")

    // ── 3) Významový text přímo v kresbě / ručně kreslené nápisy ─────────────
    if (isArtLettering) {
        return when (artTextMode) {
            ArtTextTranslationMode.KEEP_ORIGINAL -> BlockRenderDecision.Skip("art_lettering")
            ArtTextTranslationMode.ANNOTATE -> when {
                leaked -> BlockRenderDecision.Skip("leaked_token")
                block.isUntranslated -> BlockRenderDecision.Skip("untranslated")
                !hasLetters -> BlockRenderDecision.Skip("no_letters")
                awaitingRecoveryCheck -> BlockRenderDecision.Skip("art_lettering")
                else -> BlockRenderDecision.RenderAnnotation
            }
            ArtTextTranslationMode.TRANSLATE -> when {
                !hasPatch -> BlockRenderDecision.Skip("art_lettering")
                leaked -> BlockRenderDecision.Skip("leaked_token")
                block.isUntranslated -> BlockRenderDecision.Skip("untranslated")
                !hasLetters -> BlockRenderDecision.Skip("no_letters")
                else -> BlockRenderDecision.RenderInPlace
            }
        }
    }

    // ── 4) Běžná bublina (s obrysem z OCR/recovery nebo s jednolitým pozadím) ─
    val skip = bubbleSkipReason(
        isSfx = false,
        isUntranslated = block.isUntranslated,
        hasTranslatableLetters = hasLetters,
        isArtText = false,
        leakedToken = leaked,
        artLettering = false,
    )
    return if (skip != null) BlockRenderDecision.Skip(skip) else BlockRenderDecision.RenderInPlace
}

/**
 * Zda [PatchState] znamená dokončený, ale neúspěšný pokus o stavbu záplaty (nikoli stav
 * "ještě se načítá" nebo "nebylo v plánu"). Používá se pro bezpečný fallback přeloženého
 * SFX z režimu `TRANSLATE` na poznámku bez bliknutí během asynchronního výpočtu.
 */
internal fun PatchState.isFailedPatchAttempt(): Boolean = when (this) {
    PatchState.NO_BITMAP,
    PatchState.FAILED,
    PatchState.TOO_BIG,
    PatchState.EMPTY,
    PatchState.DEGENERATE_UNIFORM,
    PatchState.BAD_BITMAP,
    -> true
    PatchState.NOT_PLANNED,
    PatchState.BUILT,
    PatchState.SKIPPED_RECOVERED_FILL,
    -> false
}

/**
 * Pozice nepřekrývající poznámky v Dp souřadnicích uvnitř zobrazeného obrázku (`imageRect`).
 *
 * @param leftDp levý okraj štítku relativně k levé hraně obrázku
 * @param topDp horní okraj štítku relativně k horní hraně obrázku
 * @param maxWidthDp maximální šířka štítku v Dp
 * @param placedAbove true = štítek se nevešel pod originální blok a byl umístěn nad něj
 */
internal data class AnnotationPlacement(
    val leftDp: Float,
    val topDp: Float,
    val maxWidthDp: Float,
    val placedAbove: Boolean,
)

/**
 * Spočítá bezpečnou polohu poznámkového štítku vedle originálního bloku tak, aby:
 *  1) NIKDY nepřekrýval samotný originální SFX/nápis v kresbě,
 *  2) přednostně ležel těsně pod originálem (případně nad ním u spodního okraje stránky),
 *  3) nikdy neutekl mimo rozměry zobrazeného obrázku ([imageWidthDp] × [imageHeightDp]).
 */
internal fun computeAnnotationPlacement(
    blockLeftF: Float,
    blockTopF: Float,
    blockRightF: Float,
    blockBottomF: Float,
    imageWidthDp: Float,
    imageHeightDp: Float,
    estimatedHeightDp: Float = ANNOTATION_ESTIMATED_HEIGHT_DP,
    gapDp: Float = ANNOTATION_GAP_DP,
): AnnotationPlacement {
    val safeW = imageWidthDp.coerceAtLeast(1f)
    val safeH = imageHeightDp.coerceAtLeast(1f)
    val blockLeftDp = blockLeftF.coerceIn(0f, 1f) * safeW
    val blockTopDp = blockTopF.coerceIn(0f, 1f) * safeH
    val blockRightDp = blockRightF.coerceIn(0f, 1f) * safeW
    val blockBottomDp = blockBottomF.coerceIn(0f, 1f) * safeH

    val maxWidthDp = (safeW * ANNOTATION_MAX_WIDTH_FRACTION)
        .coerceIn(ANNOTATION_MIN_WIDTH_DP.coerceAtMost(safeW), ANNOTATION_MAX_WIDTH_DP.coerceAtMost(safeW))
    val blockCenterX = (blockLeftDp + blockRightDp) / 2f
    val maxLeft = (safeW - maxWidthDp - ANNOTATION_EDGE_MARGIN_DP).coerceAtLeast(0f)
    val minLeft = ANNOTATION_EDGE_MARGIN_DP.coerceAtMost(maxLeft)
    val leftDp = (blockCenterX - maxWidthDp / 2f).coerceIn(minLeft, maxLeft)

    val belowTop = blockBottomDp + gapDp
    val fitsBelow = belowTop + estimatedHeightDp <= safeH - ANNOTATION_EDGE_MARGIN_DP
    val aboveTop = blockTopDp - gapDp - estimatedHeightDp
    val placedAbove = !fitsBelow && aboveTop >= ANNOTATION_EDGE_MARGIN_DP
    val topDp = when {
        fitsBelow -> belowTop
        placedAbove -> aboveTop
        else -> (safeH - estimatedHeightDp - ANNOTATION_EDGE_MARGIN_DP).coerceAtLeast(0f)
    }

    return AnnotationPlacement(
        leftDp = leftDp,
        topDp = topDp,
        maxWidthDp = maxWidthDp,
        placedAbove = placedAbove,
    )
}

private const val ANNOTATION_GAP_DP = 3f
private const val ANNOTATION_EDGE_MARGIN_DP = 4f
private const val ANNOTATION_ESTIMATED_HEIGHT_DP = 24f
private const val ANNOTATION_MIN_WIDTH_DP = 72f
private const val ANNOTATION_MAX_WIDTH_DP = 180f
private const val ANNOTATION_MAX_WIDTH_FRACTION = 0.55f
