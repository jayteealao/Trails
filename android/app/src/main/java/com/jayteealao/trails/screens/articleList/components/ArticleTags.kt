package com.jayteealao.trails.screens.articleList.components

import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.tooling.preview.Preview
import com.jayteealao.trails.screens.theme.TrailsTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private const val MotionMillis = 150

/**
 * The tag row of a list item: the applied tags, then the backend's suggestions as dashed chips,
 * then the chip that opens the tag sheet.
 *
 * Each tag keeps the slot it was first shown in while the row stays on screen, so a suggestion
 * that the reader approves turns into an applied chip in place, its fill crossfading over 150 ms,
 * and a dismissed one fades and collapses its width over 150 ms (with reduced motion, it only
 * fades). A tap on an applied chip or on the add chip opens the tag sheet; a tap on a suggested
 * chip opens its menu. A row with no suggestion shows only its applied tags and the add chip.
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
    val names = applied + suggested.filterNot { it in applied }
    val slots = remember { TagSlots() }
    val shown = slots.arrange(names)
    val reducedMotion = rememberReducedMotion()
    val exit = remember(reducedMotion) {
        val fade = fadeOut(tween(MotionMillis, easing = FastOutSlowInEasing))
        if (reducedMotion) fade else fade + shrinkHorizontally(tween(MotionMillis, easing = FastOutSlowInEasing))
    }
    FlowRow(
        modifier = modifier.wrapContentHeight(),
        // Each chip keeps a 48 dp touch target in the layout, so rows of 32 dp chips sit apart
        // without a gap of their own and no two touch targets overlap.
        verticalArrangement = Arrangement.spacedBy(0.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        shown.forEach { tag ->
            key(tag) {
                val present = tag in names
                val visibility = remember { MutableTransitionState(true) }
                visibility.targetState = present
                if (!present && visibility.isIdle && !visibility.currentState) {
                    SideEffect { slots.release(tag) }
                }
                AnimatedVisibility(visibleState = visibility, exit = exit) {
                    TagSlot(
                        tag = tag,
                        applied = tag in applied,
                        present = present,
                        pending = tag in pending,
                        failed = failed == tag,
                        onOpenSheet = onOpenSheet,
                        onApprove = onApprove,
                        onDismiss = onDismiss,
                        onClearError = onClearError,
                    )
                }
            }
        }
        TagChip(name = "", kind = TagChipKind.Add, onClick = onOpenSheet)
    }
}

/**
 * One tag of the row, applied or suggested, at one place in the composition, so that a change
 * from suggested to applied crossfades the chip rather than replacing it. A suggested chip opens
 * its menu; the menu stays open while Approve or Dismiss is written and closes when the tag is no
 * longer suggested; closing it clears the error of a failed change.
 */
@Composable
private fun TagSlot(
    tag: String,
    applied: Boolean,
    present: Boolean,
    pending: Boolean,
    failed: Boolean,
    onOpenSheet: () -> Unit,
    onApprove: (String) -> Unit,
    onDismiss: (String) -> Unit,
    onClearError: () -> Unit,
) {
    val held = LocalHeldSuggestion.current == tag
    var expanded by remember { mutableStateOf(held) }
    val suggested = present && !applied
    LaunchedEffect(suggested) {
        if (!suggested) expanded = false
    }
    SuggestionMenu(
        tag = tag,
        pending = pending,
        expanded = expanded && suggested,
        error = failed,
        onApprove = { onApprove(tag) },
        onDismiss = { onDismiss(tag) },
        onDismissRequest = {
            expanded = false
            if (failed) onClearError()
        },
    ) {
        TagChip(
            name = tag,
            kind = if (applied) TagChipKind.Applied else TagChipKind.Suggested,
            onClick = { if (applied) onOpenSheet() else expanded = true },
        )
    }
}

/**
 * The suggested tag whose menu starts open, for the held design states and the previews; null in
 * the app, where a menu opens only on a tap.
 */
internal val LocalHeldSuggestion = staticCompositionLocalOf<String?> { null }

/** Whether the person turned animations off: the animator duration scale of the phone is 0. */
@Composable
internal fun rememberReducedMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    return remember(resolver) {
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
}

/**
 * The order of the tags of one row while it stays on screen: a tag keeps its slot, a new tag
 * joins at the end, and the slot of a tag that left the row is freed once its exit has played.
 */
internal class TagSlots {
    private val order = mutableListOf<String>()

    /** [names] and the tags still leaving, in their slots; the first call keeps the order of [names]. */
    fun arrange(names: List<String>): List<String> {
        names.forEach { if (it !in order) order.add(it) }
        return order.toList()
    }

    /** Frees the slot of [tag], which left the row. */
    fun release(tag: String) {
        order.remove(tag)
    }
}

/** A 44-character tag, eight applied tags and four suggestions, at the narrowest phone width. */
private val WorstApplied = listOf(
    "algorithms", "database", "zig", "performance-engineering-and-observability-x", "rust",
    "sqlite", "compilers", "systems",
)
private val WorstSuggested = listOf("memory-safety", "benchmarks", "libc", "ethics")

@Composable
private fun TagSectionWorst() {
    Surface {
        TagSection(
            applied = WorstApplied,
            suggested = WorstSuggested,
            onOpenSheet = {},
            pending = setOf("benchmarks"),
            modifier = Modifier
                .width(360.dp)
                .padding(16.dp),
        )
    }
}

@Preview(name = "Tag row, worst case, light", widthDp = 360)
@Composable
internal fun TagSectionWorstPreview() {
    TrailsTheme(darkTheme = false) { TagSectionWorst() }
}

@Preview(name = "Tag row, worst case, dark", widthDp = 360)
@Composable
internal fun TagSectionWorstDarkPreview() {
    TrailsTheme(darkTheme = true) { TagSectionWorst() }
}
