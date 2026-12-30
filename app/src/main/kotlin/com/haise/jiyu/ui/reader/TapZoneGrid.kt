package com.haise.jiyu.ui.reader

enum class TapZoneAction {
    NONE, SHOW_PANEL, PREV_PAGE, NEXT_PAGE, PREV_CHAPTER, NEXT_CHAPTER,
    TOGGLE_TRANSLATE, TOGGLE_BOOKMARK, TOGGLE_AUTO_SCROLL,
}

// 9 akcí v row-major pořadí: top-left, top-center, top-right, mid-left, mid-center, mid-right, ...
data class TapZoneGrid(val grid: List<TapZoneAction>) {
    constructor() : this(DEFAULT_GRID)

    operator fun get(row: Int, col: Int): TapZoneAction =
        grid.getOrElse(row * 3 + col) { TapZoneAction.NONE }

    fun withAction(row: Int, col: Int, action: TapZoneAction): TapZoneGrid =
        TapZoneGrid(grid.toMutableList().also { it[row * 3 + col] = action })

    fun serialize(): String = grid.joinToString(",") { it.name }

    companion object {
        val DEFAULT_GRID: List<TapZoneAction> = listOf(
            TapZoneAction.NONE,        TapZoneAction.SHOW_PANEL,  TapZoneAction.NONE,
            TapZoneAction.PREV_PAGE,   TapZoneAction.SHOW_PANEL,  TapZoneAction.NEXT_PAGE,
            TapZoneAction.NONE,        TapZoneAction.NONE,         TapZoneAction.NONE,
        )

        /** Default long-tap grid leaves every cell NONE so long-press opens the share/save sheet. */
        val DEFAULT_LONG_TAP_GRID: List<TapZoneAction> = List(9) { TapZoneAction.NONE }

        fun deserialize(s: String, fallback: List<TapZoneAction> = DEFAULT_GRID): TapZoneGrid {
            if (s.isBlank()) return TapZoneGrid(fallback)
            return try {
                val actions = s.split(",").mapNotNull {
                    runCatching { TapZoneAction.valueOf(it.trim()) }.getOrNull()
                }
                if (actions.size == 9) TapZoneGrid(actions) else TapZoneGrid(fallback)
            } catch (_: Exception) { TapZoneGrid(fallback) }
        }
    }
}
