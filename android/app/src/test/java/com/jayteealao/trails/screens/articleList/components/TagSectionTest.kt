package com.jayteealao.trails.screens.articleList.components

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import com.jayteealao.trails.screens.theme.TrailsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The tag row of a list item: its order, its suggested chips, its menu and its worst case. */
@RunWith(RobolectricTestRunner::class)
// Plain Application so Robolectric does not boot the Hilt app, whose onCreate starts Firebase.
@Config(sdk = [33], qualifiers = "w412dp-h915dp", application = Application::class)
class TagSectionTest {

    @get:Rule
    val rule = createComposeRule()

    private var sheets = 0
    private val approved = mutableListOf<String>()
    private val dismissed = mutableListOf<String>()

    private fun show(
        applied: List<String>,
        suggested: List<String>,
        pending: Set<String> = emptySet(),
        width: Int = 380,
    ) {
        rule.setContent {
            TrailsTheme(darkTheme = false) {
                Box(Modifier.width(width.dp).testTag(ROW)) {
                    TagSection(
                        applied = applied,
                        suggested = suggested,
                        onOpenSheet = { sheets++ },
                        pending = pending,
                        onApprove = { approved += it },
                        onDismiss = { dismissed += it },
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun bounds(text: String): DpRect =
        rule.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun DpRect.before(other: DpRect) =
        top < other.top || (top == other.top && left < other.left)

    @Test
    fun appliedThenSuggestedThenAdd() {
        show(applied = listOf("algorithms", "database"), suggested = listOf("zig"))

        val add = rule.onNodeWithContentDescription("Add tag", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(bounds("algorithms").before(bounds("database")))
        assertTrue(bounds("database").before(bounds("zig")))
        assertTrue(bounds("zig").before(add))
    }

    @Test
    fun theSuggestedChip_saysWhatATapDoes() {
        show(applied = listOf("database"), suggested = listOf("zig"))

        rule.onNodeWithContentDescription(SUGGESTED_ZIG).assertExists()
        rule.onNode(hasText("database") and hasClickAction()).assertExists()
    }

    @Test
    fun appliedChips_haveNoSparkle_onTheList() {
        show(applied = listOf("algorithms", "database"), suggested = emptyList())

        rule.onAllNodesWithContentDescription("added automatically", useUnmergedTree = true)
            .fetchSemanticsNodes()
            .let { assertTrue(it.isEmpty()) }
    }

    @Test
    fun aRowWithNoSuggestion_hasNoMenu_andItsChipsOpenTheSheet() {
        show(applied = listOf("algorithms"), suggested = emptyList())

        rule.onNode(hasText("algorithms") and hasClickAction()).performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Approve tag").assertDoesNotExist()
        rule.onNodeWithText("Dismiss").assertDoesNotExist()
        assertEquals(1, sheets)
        rule.onNode(hasContentDescription("Add tag") and hasClickAction()).performClick()
        assertEquals(2, sheets)
    }

    @Test
    fun theMenuOfAPendingTag_saysItIsNew_andHasTwoTallRows() {
        show(applied = listOf("database"), suggested = listOf("zig"), pending = setOf("zig"))

        rule.onNodeWithContentDescription(SUGGESTED_ZIG).performClick()
        rule.waitForIdle()

        rule.onNodeWithText("approving adds it to your tags", substring = true).assertExists()
        rule.onNodeWithText("Approve tag").assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Dismiss").assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Approve tag").performClick()
        rule.waitForIdle()
        assertEquals(listOf("zig"), approved)
    }

    @Test
    fun dismiss_fromTheMenu_callsDismiss() {
        show(applied = emptyList(), suggested = listOf("zig"))

        rule.onNodeWithContentDescription(SUGGESTED_ZIG).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Dismiss").performClick()
        rule.waitForIdle()

        assertEquals(listOf("zig"), dismissed)
    }

    @Test
    fun theWorstRow_keepsTallTargets_noOverlap_andStaysInTheRow() {
        show(applied = WORST_APPLIED, suggested = WORST_SUGGESTED, pending = setOf("benchmarks"), width = 328)

        val chips = rule.onAllNodes(hasClickAction()).fetchSemanticsNodes()
        assertEquals(WORST_APPLIED.size + WORST_SUGGESTED.size + 1, chips.size)
        val minimum = with(rule.density) { 48.dp.toPx() }
        chips.forEachIndexed { i, chip ->
            assertTrue("chip $i has a touch height under 48 dp", chip.touchBoundsInRoot.height >= minimum - 0.5f)
        }
        val rects: List<Rect> = chips.map { it.boundsInRoot }
        for (i in rects.indices) {
            for (j in i + 1 until rects.size) {
                assertFalse("chips $i and $j overlap", rects[i].overlaps(rects[j]))
            }
        }
        val row = rule.onNodeWithTag(ROW).getUnclippedBoundsInRoot()
        val long = rule.onNode(hasText(LONG_TAG) and hasClickAction()).getUnclippedBoundsInRoot()
        assertTrue("the long chip ends at ${long.right}, past ${row.right}", long.right <= row.right)
    }

    private companion object {
        const val ROW = "row"
        const val SUGGESTED_ZIG = "Suggested tag: zig. Tap to approve or dismiss."
        const val LONG_TAG = "performance-engineering-and-observability-x"
        val WORST_APPLIED = listOf("algorithms", "database", "zig", LONG_TAG, "rust", "sqlite", "compilers", "systems")
        val WORST_SUGGESTED = listOf("memory-safety", "benchmarks", "libc", "ethics")
    }
}
