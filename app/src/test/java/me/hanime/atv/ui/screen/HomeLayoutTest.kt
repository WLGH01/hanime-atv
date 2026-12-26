package me.hanime.atv.ui.screen

import me.hanime.atv.data.HanimeCard
import me.hanime.atv.data.HistoryItem
import me.hanime.atv.data.HomeRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeLayoutTest {
    private fun card(code: String) = HanimeCard(code, code, "")
    private fun watched(code: String) = HistoryItem(code, code, "", 30, 100, 0)
    private val rows = listOf(
        HomeRow("更多推荐", listOf(card("A"))),
        HomeRow("更多推荐", listOf(card("B"), card("A"))),
    )

    @Test
    fun preservesOriginalShelfWhenHistoryAppearsAndTitlesRepeat() {
        val key = homeShelves(rows, emptyList())[1].key
        val after = homeShelves(rows, listOf(watched("A")))
        assertEquals(HomeCardPosition(2, 1), after.findCard(key, "A"))
    }

    @Test
    fun followsWatchedCardWhenProgressChangesTheOrder() {
        val before = homeShelves(rows, listOf(watched("B"), watched("A")))
        val after = homeShelves(rows, listOf(watched("A"), watched("B")))
        assertEquals(HomeCardPosition(0, 0), after.findCard(before.first().key, "A"))
        assertEquals(0.3f, after.first().progress.getValue("A"), 0.001f)
    }

    @Test
    fun fallsBackToHeroWhenHistoryIsRemovedOrCardDropsOut() {
        val key = homeShelves(rows, listOf(watched("A"))).first().key
        assertNull(homeShelves(rows, emptyList()).findCard(key, "A"))
        val history = (1..12).map { watched(it.toString()) } + watched("A")
        assertNull(homeShelves(rows, history).findCard(key, "A"))
    }

    @Test
    fun reservesFirstRowSpaceAtEverySettingsScale() {
        for (scale in listOf(0.8f, 0.9f, 1f, 1.1f, 1.2f)) {
            val height = 540f / scale
            val hero = homeHeroHeightDp(height)
            check(hero in 196f..300f)
            check(height - hero >= 254f - 0.01f)
        }
        assertEquals(286f, homeHeroHeightDp(540f), 0.01f)
    }
}
