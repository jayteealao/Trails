package com.jayteealao.trails.screens.articleList.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * The tag row of a list item: the applied tags, then the backend's suggestions as dashed chips,
 * then the chip that opens the tag sheet.
 *
 * Each tag keeps the slot it was first shown in while the row stays on screen, so a suggestion
 * that the reader approves turns into an applied chip in place rather than jumping. A tap on an
 * applied chip or on the add chip opens the tag sheet. A row with no suggestion shows only its
 * applied tags and the add chip.
 *
 * @param applied the tags on the article.
 * @param suggested the backend's suggestions for the article; empty where the row offers none.
 * @param pending the proposed tags the library does not hold yet.
 * @param onOpenSheet opens the tag sheet of the article.
 * @param onApprove applies a suggested tag.
 * @param onDismiss dismisses a suggested tag.
 * @param failed the suggested tag whose last change failed, or null.
 * @param onClearError clears [failed].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagSection(
    applied: List<String>,
    suggested: List<String>,
    onOpenSheet: () -> Unit,
    modifier: Modifier = Modifier,
    pending: Set<String> = emptySet(),
    onApprove: (String) -> Unit = {},
    onDismiss: (String) -> Unit = {},
    failed: String? = null,
    onClearError: () -> Unit = {},
) {
    val slots = remember { TagSlots() }
    val shown = slots.arrange(applied + suggested.filterNot { it in applied })
    FlowRow(
        modifier = modifier.wrapContentHeight(),
        // Each chip keeps a 48 dp touch target in the layout, so rows of 32 dp chips sit apart
        // without a gap of their own and no two touch targets overlap.
        verticalArrangement = Arrangement.spacedBy(0.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        shown.forEach { tag ->
            if (tag in applied) {
                TagChip(name = tag, kind = TagChipKind.Applied, onClick = onOpenSheet)
            } else {
                TagChip(name = tag, kind = TagChipKind.Suggested, onClick = {})
            }
        }
        TagChip(name = "", kind = TagChipKind.Add, onClick = onOpenSheet)
    }
}

/**
 * The order of the tags of one row while it stays on screen: a tag keeps its slot, a new tag
 * joins at the end and a tag that left the row frees its slot.
 */
internal class TagSlots {
    private val order = mutableListOf<String>()

    /** The [names] in their slots; the first call keeps the order of [names]. */
    fun arrange(names: List<String>): List<String> {
        order.retainAll(names.toSet())
        names.forEach { if (it !in order) order.add(it) }
        return order.toList()
    }
}
