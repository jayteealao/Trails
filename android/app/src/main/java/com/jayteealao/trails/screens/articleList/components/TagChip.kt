package com.jayteealao.trails.screens.articleList.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jayteealao.trails.R

/** How a [TagChip] draws one tag, by what the tag is to the article. */
sealed interface TagChipKind {
    /** A tag on the article, shown on the list. Manual and automatic tags look the same here. */
    data object Applied : TagChipKind

    /** A tag the backend suggests for the article: a dashed outline and no fill. */
    data object Suggested : TagChipKind

    /**
     * A tag on the article, shown in the tag sheet. [auto] marks a tag that was added
     * automatically: the sheet draws a sparkle after its name.
     */
    data class Selected(val auto: Boolean = false) : TagChipKind

    /** A tag of the library that the article does not carry, offered in the tag sheet. */
    data object Available : TagChipKind

    /** The chip that opens the tag sheet to add a tag. */
    data object Add : TagChipKind
}

/** Whether a tap puts the tag on or takes it off (the sheet's chips), rather than opening something. */
private val TagChipKind.toggles: Boolean
    get() = this is TagChipKind.Selected || this == TagChipKind.Available

private val ChipShape = RoundedCornerShape(8.dp)

/** How much of its 48 dp touch target a chip does not claim in the layout of its row. */
private val RowTrim = 8.dp
/**
 * The one tag motion: an approved chip crossfades its fill and outline, and a dismissed chip fades
 * and collapses its width, both over 150 ms with standard easing.
 */
internal const val TagMotionMillis = 150
internal val TagMotionEasing = FastOutSlowInEasing

/**
 * One tag as a chip, for the list rows and the tag sheet alike, so both draw a tag the same way.
 *
 * The chip is drawn 32 dp high with 8 dp corners and a one-line label that ellipsizes at the width
 * it is given, and it keeps a 48 dp touch target. An applied or selected tag is filled with the
 * applied-chip tint; a suggested tag has no fill and a dashed outline, so the difference is a
 * shape, not only a colour. A change of kind crossfades the fill and the outline over 150 ms.
 *
 * @param name the tag name; empty for [TagChipKind.Add].
 * @param kind what the tag is to the article.
 * @param onClick what a tap does.
 */
@Composable
fun TagChip(
    name: String,
    kind: TagChipKind,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val filled = kind is TagChipKind.Applied || kind is TagChipKind.Selected
    val fade = tween<Color>(TagMotionMillis, easing = TagMotionEasing)
    val container by animateColorAsState(
        targetValue = when {
            filled -> colors.primary.copy(alpha = 0.16f)
            // An available tag of the sheet sits on the surface-variant fill of the design.
            kind == TagChipKind.Available -> colors.surfaceVariant
            else -> Color.Transparent
        },
        animationSpec = fade,
        label = "tagChipFill",
    )
    val label by animateColorAsState(
        targetValue = if (filled || kind == TagChipKind.Available) colors.primary else colors.onSurfaceVariant,
        animationSpec = fade,
        label = "tagChipLabel",
    )
    val dash by animateColorAsState(
        targetValue = if (kind is TagChipKind.Suggested) colors.primary else Color.Transparent,
        animationSpec = fade,
        label = "tagChipDash",
    )
    val focusRing = colors.primary
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val border: BorderStroke? = when (kind) {
        TagChipKind.Available -> FilterChipDefaults.filterChipBorder(enabled = true, selected = false)
        else -> null
    }
    val description = if (kind is TagChipKind.Suggested) {
        "Suggested tag: $name. Tap to approve or dismiss."
    } else {
        null
    }

    val chipModifier = Modifier
        .drawBehind {
            val corner = CornerRadius(8.dp.toPx())
            if (dash.alpha > 0f) {
                val stroke = 1.dp.toPx()
                drawRoundRect(
                    color = dash,
                    topLeft = Offset(stroke / 2, stroke / 2),
                    size = Size(size.width - stroke, size.height - stroke),
                    cornerRadius = corner,
                    style = Stroke(
                        width = stroke,
                        pathEffect = PathEffect.dashPathEffect(
                            floatArrayOf(4.dp.toPx(), 3.dp.toPx()),
                            0f,
                        ),
                    ),
                )
            }
            if (focused) {
                val ring = 2.dp.toPx()
                drawRoundRect(
                    color = focusRing,
                    topLeft = Offset(ring / 2, ring / 2),
                    size = Size(size.width - ring, size.height - ring),
                    cornerRadius = corner,
                    style = Stroke(width = ring),
                )
            }
        }
        .then(
            if (description != null) {
                Modifier.semantics { contentDescription = description }
            } else {
                Modifier
            },
        )
    val chipLabel: @Composable () -> Unit = {
        if (kind != TagChipKind.Add) {
            Text(
                text = name,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    val leadingIcon: (@Composable () -> Unit)? = if (kind == TagChipKind.Add) {
        {
            Icon(
                painter = painterResource(id = R.drawable.add_24px),
                contentDescription = "Add tag",
                tint = colors.primary,
                modifier = Modifier.size(20.dp),
            )
        }
    } else {
        null
    }
    val trailingIcon: (@Composable () -> Unit)? = if (kind is TagChipKind.Selected && kind.auto) {
        {
            Icon(
                painter = painterResource(id = R.drawable.auto_awesome_24px),
                contentDescription = "added automatically",
                tint = colors.primary,
                modifier = Modifier.size(18.dp),
            )
        }
    } else {
        null
    }

    // The outer box keeps the 48 dp touch target; the chip inside is drawn at 32 dp, so the dashed
    // outline and the focus ring follow the drawn chip, not the touch area. The box tells the row
    // it is 8 dp shorter than its target (4 dp off each edge), so wrapped rows of chips sit the
    // design's 8 dp apart instead of 16; the 48 dp target still receives the touches.
    Box(
        modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val trim = minOf(RowTrim.roundToPx(), placeable.height)
                layout(placeable.width, placeable.height - trim) {
                    placeable.place(0, -trim / 2)
                }
            }
            .minimumInteractiveComponentSize(),
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
            if (kind.toggles) {
                // The sheet's chips put a tag on or take it off: a toggle, announced with its state.
                FilterChip(
                    selected = filled,
                    onClick = onClick,
                    label = chipLabel,
                    modifier = chipModifier,
                    leadingIcon = leadingIcon,
                    trailingIcon = trailingIcon,
                    shape = ChipShape,
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = container,
                        labelColor = label,
                        selectedContainerColor = container,
                        selectedLabelColor = label,
                    ),
                    border = border,
                    interactionSource = interactionSource,
                )
            } else {
                // The list's chips open the tag sheet or a menu: a button, with no checked state.
                AssistChip(
                    onClick = onClick,
                    label = chipLabel,
                    modifier = chipModifier,
                    leadingIcon = leadingIcon,
                    trailingIcon = trailingIcon,
                    shape = ChipShape,
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = container,
                        labelColor = label,
                    ),
                    border = border,
                    interactionSource = interactionSource,
                )
            }
        }
    }
}
