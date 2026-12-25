package com.haise.jiyu.translate

import kotlin.math.max

/**
 * Převede obrys bubliny na masku interiéru `pw`x`ph` pro [buildTextPatch]. [toX]/[toY] mapují
 * normované souřadnice obrysu na pixely masky.
 *
 * Obrys je vzorkovaný jen po několika řádcích zmenšené stránky, kdežto záplata se počítá v plném
 * rozlišení. Hrany se proto mezi sousedními vzorky dopočítají - bez toho byl uvnitř jen každý
 * několikátý řádek a v pruzích mezi nimi zůstával pod překladem původní text.
 *
 * `null` = obrys do masky vůbec nezasahuje.
 */
internal fun rasterizeShape(
    shape: List<BubbleShapePoint>?,
    pw: Int,
    ph: Int,
    toX: (Float) -> Int,
    toY: (Float) -> Int,
): BooleanArray? {
    if (shape.isNullOrEmpty() || pw <= 0 || ph <= 0) return null
    val inside = BooleanArray(pw * ph)
    var any = false

    fun fillRow(y: Int, left: Int, right: Int) {
        if (y !in 0 until ph) return
        for (x in left.coerceIn(0, pw) until right.coerceIn(0, pw)) {
            inside[y * pw + x] = true
            any = true
        }
    }

    for (i in shape.indices) {
        val from = shape[i]
        val to = shape.getOrElse(i + 1) { from }
        val y0 = toY(from.yF)
        val steps = max(1, toY(to.yF) - y0)
        val left0 = toX(from.leftF)
        val right0 = toX(from.rightF)
        val left1 = toX(to.leftF)
        val right1 = toX(to.rightF)
        for (step in 0 until steps) {
            fillRow(y0 + step, left0 + (left1 - left0) * step / steps, right0 + (right1 - right0) * step / steps)
        }
    }
    return if (any) inside else null
}
