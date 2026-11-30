package com.jayteealao.trails.screens.articleList.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jayteealao.trails.R

/** The words the menu shows when its change could not be written on the phone. */
const val SuggestionErrorText = "Couldn’t save that change on this phone. Try again."

/**
 * The small menu of one suggested tag: its name, then "Approve tag" and "Dismiss".
 *
 * The menu drops from [anchor], the suggested chip, with no scrim and no dialog. For a [pending]
 * tag, one the library does not hold yet, the header adds that approving adds it to the reader's
 * tags. The header wraps a long name. While [error] is true, the header instead says the change
 * could not be saved, as an announced alert; the menu stays open so the reader can try again.
 *
 * @param tag the suggested tag.
 * @param pending whether approving creates the tag in the library.
 * @param expanded whether the menu shows.
 * @param error whether the last approve or dismiss failed.
 * @param onApprove applies the tag to the article.
 * @param onDismiss drops the suggestion, and the backend never suggests it on this article again.
 * @param onDismissRequest closes the menu.
 * @param anchor the chip the menu belongs to.
 */
@Composable
fun SuggestionMenu(
    tag: String,
    pending: Boolean,
    expanded: Boolean,
    error: Boolean,
    onApprove: () -> Unit,
    onDismiss: () -> Unit,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    anchor: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(modifier) {
        anchor()
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            // The surface colour of the design, so the menu stands apart from the raised sheet.
            containerColor = colors.surface,
            modifier = Modifier.widthIn(max = 280.dp),
        ) {
            val small = MaterialTheme.typography.labelLarge.copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.Normal,
            )
            if (error) {
                // The failure takes the head of the menu and is announced at once, because focus
                // stays on the item the reader tapped.
                Text(
                    text = SuggestionErrorText,
                    style = small,
                    color = colors.error,
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .semantics { liveRegion = LiveRegionMode.Assertive },
                )
            } else {
                Text(
                    text = buildAnnotatedString {
                        if (pending) append("New tag: ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(tag) }
                        if (pending) append(" · approving adds it to your tags")
                    },
                    style = small,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            val item = MaterialTheme.typography.bodyLarge
            DropdownMenuItem(
                text = { Text("Approve tag", style = item) },
                onClick = onApprove,
                leadingIcon = {
                    Icon(
                        painter = painterResource(id = R.drawable.check_24px),
                        contentDescription = null,
                        tint = colors.primary,
                    )
                },
                modifier = Modifier.heightIn(min = 48.dp),
            )
            DropdownMenuItem(
                text = { Text("Dismiss", style = item) },
                onClick = onDismiss,
                leadingIcon = {
                    Icon(
                        painter = painterResource(id = R.drawable.close_24px),
                        contentDescription = null,
                        tint = colors.primary,
                    )
                },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
}
