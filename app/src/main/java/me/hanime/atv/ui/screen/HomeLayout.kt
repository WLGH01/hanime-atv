package me.hanime.atv.ui.screen

import me.hanime.atv.data.HanimeCard
import me.hanime.atv.data.HistoryItem
import me.hanime.atv.data.HomeRow

internal data class HomeShelf(
    val key: String,
    val row: HomeRow,
    val progress: Map<String, Float> = emptyMap(),
)

internal fun homeShelves(rows: List<HomeRow>, history: List<HistoryItem>): List<HomeShelf> = buildList {
    if (history.isNotEmpty()) {
        val recent = history.take(12)
        add(
            HomeShelf(
                key = "history",
                row = HomeRow("继续观看", recent.map { HanimeCard(it.code, it.title, it.cover) }),
                progress = recent.associate { it.code to it.progress },
            ),
        )
    }
    // 普通栏目可能同名，且「继续观看」可能在首次播放后插入。
    rows.forEachIndexed { index, row -> add(HomeShelf("row:$index:${row.title}", row)) }
}

internal data class HomeCardPosition(val shelfIndex: Int, val cardIndex: Int)

internal fun List<HomeShelf>.findCard(shelfKey: String?, code: String?): HomeCardPosition? {
    val shelfIndex = indexOfFirst { it.key == shelfKey }
    if (shelfIndex < 0) return null
    val cardIndex = this[shelfIndex].row.items.indexOfFirst { it.code == code }
    if (cardIndex < 0) return null
    return HomeCardPosition(shelfIndex, cardIndex)
}

// 首排要容纳栏目名、16:9 封面、三行文字和焦点留白。缩放时仍为大图按钮留出空间。
internal fun homeHeroHeightDp(viewportHeightDp: Float): Float =
    (viewportHeightDp - 254f).coerceIn(196f, 300f)
