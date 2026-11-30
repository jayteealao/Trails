package com.jayteealao.trails.screens.tagManagement

import android.app.Application
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.jayteealao.trails.data.ArticleRepository
import com.jayteealao.trails.data.TagChange
import com.jayteealao.trails.data.local.database.ArticleDao
import com.jayteealao.trails.data.local.database.TagRow
import com.jayteealao.trails.data.local.database.TagVocabularyEntry
import com.jayteealao.trails.data.models.ArticleItem
import com.jayteealao.trails.network.ArticleTags
import com.jayteealao.trails.screens.theme.TrailsTheme
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The tag sheet: its sections, its suggestions, its empty lines and its duplicate rule. */
@RunWith(RobolectricTestRunner::class)
// Plain Application so Robolectric does not boot the Hilt app, whose onCreate starts Firebase.
@Config(sdk = [33], qualifiers = "w412dp-h915dp", application = Application::class)
class TagSheetTest {

    @get:Rule
    val rule = createComposeRule()

    private val article = ArticleItem(itemId = "a", title = "A river in winter", url = "https://example.com/a")
    private val rows = MutableStateFlow<List<ArticleTags>>(emptyList())
    private val vocabulary = MutableStateFlow<List<TagVocabularyEntry>>(emptyList())
    private val tags = MutableStateFlow<List<String>>(emptyList())
    private val repository = mockk<ArticleRepository>(relaxed = true) {
        every { allTags() } returns tags
        every { observeTagRows("a") } returns rows
        every { observeVocabulary() } returns vocabulary
    }
    private val dao = mockk<ArticleDao> {
        coEvery { getArticlesByIds(listOf("a")) } returns listOf(article)
    }

    private fun show() {
        val viewModel = TagManagementViewModel(repository, dao, Dispatchers.Unconfined)
        rule.setContent {
            TrailsTheme(darkTheme = false) {
                TagManagementScreen(articleId = "a", tagManagementViewModel = viewModel)
            }
        }
        rule.waitUntil(WAIT_MILLIS) {
            rule.onAllNodes(hasText("Manage tags")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun seed() {
        rows.value = listOf(
            ArticleTags("a", "database", state = TagRow.APPLIED, origin = TagRow.AUTO),
            ArticleTags("a", "zig", state = TagRow.APPLIED, origin = TagRow.MANUAL),
            ArticleTags("a", "performance", state = TagRow.SUGGESTED, origin = TagRow.AUTO),
        )
        vocabulary.value = listOf(
            TagVocabularyEntry("performance", TagRow.PENDING, TagRow.AUTO, createdAt = 0, updatedAt = 0),
        )
        tags.value = listOf("database", "zig", "rivers", "cities")
    }

    private fun top(text: String) = rule.onNodeWithText(text).getUnclippedBoundsInRoot().top

    @Test
    fun suggestedComesFirst_thenSelected_thenAvailable() {
        seed()
        show()

        assertTrue(top("Suggested") < top("Selected tags"))
        assertTrue(top("Selected tags") < top("Available tags"))
        rule.onNodeWithContentDescription("Suggested tag: performance. Tap to approve or dismiss.").assertExists()
        rule.onNodeWithText("Refresh suggestions").assertDoesNotExist()
    }

    @Test
    fun theAutoChip_carriesItsSparkle_andSelectedChipsAreSelected() {
        seed()
        show()

        rule.onNodeWithContentDescription("added automatically", useUnmergedTree = true).assertExists()
        rule.onNode(hasText("database") and hasClickAction() and isSelected()).assertExists()
        rule.onNode(hasText("zig") and hasClickAction() and isSelected()).assertExists()
        rule.onNode(hasText("rivers") and hasClickAction()).assert(
            androidx.compose.ui.test.SemanticsMatcher("not selected") { node ->
                node.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Selected) { false } == false
            },
        )
    }

    @Test
    fun anEmptyArticle_andAnEmptyLibrary_sayWhatToDo() {
        show()

        rule.onNodeWithText(NO_ARTICLE_TAGS).assertExists()
        rule.onNodeWithText(NO_LIBRARY_TAGS).assertExists()
        rule.onNodeWithText("Suggested").assertDoesNotExist()
    }

    @Test
    fun typingATagAlreadyOnTheArticle_saysSo_andAddsNothing() {
        seed()
        show()

        rule.onNode(hasSetTextAction()).performTextInput("ZIG")
        rule.onNode(hasText("Add") and hasClickAction()).performClick()
        rule.waitForIdle()

        rule.onNodeWithText("“zig” is already one of your tags.").assertExists()
        coVerify(exactly = 0) { repository.addTag(any(), any()) }
    }

    @Test
    fun aNewName_isAdded() {
        seed()
        show()

        rule.onNode(hasSetTextAction()).performTextInput("Rivers")
        rule.onNode(hasText("Add") and hasClickAction()).performClick()
        rule.waitForIdle()

        // A name the library holds in another case adds that tag, not a second spelling.
        coVerify(exactly = 1) { repository.addTag("a", "rivers") }
    }

    @Test
    fun approve_fromTheSheetsMenu_callsTheRepository() {
        seed()
        coEvery { repository.approveSuggestion("a", "performance") } returns
            TagChange("a", "performance", TagRow.SUGGESTED, TagRow.PENDING)
        show()

        rule.onNodeWithContentDescription("Suggested tag: performance. Tap to approve or dismiss.").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("approving adds it to your tags", substring = true).assertExists()
        rule.onNodeWithText("Approve tag").performClick()
        rule.waitForIdle()

        coVerify(exactly = 1) { repository.approveSuggestion("a", "performance") }
        rule.waitUntil(WAIT_MILLIS) {
            rule.onAllNodes(hasText("Added tag “performance”")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun theAddButton_hasATallTouchTarget() {
        show()

        rule.onNode(hasSetTextAction()).performTextInput("rivers")
        val add = rule.onNode(hasText("Add") and hasClickAction()).fetchSemanticsNode()
        val minimum = with(rule.density) { 48.dp.toPx() }
        assertTrue(add.touchBoundsInRoot.height >= minimum - 0.5f)
    }

    private companion object {
        const val WAIT_MILLIS = 5_000L
    }
}
