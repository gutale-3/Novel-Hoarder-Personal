package com.example.ui

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.example.NovelHoarderApp
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.LibraryPrefs
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.PluginManagementScreen
import com.example.ui.screens.ReaderScreen
import com.example.ui.screens.ScrapeScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.UpdatesScreen
import com.example.ui.theme.NovelHoarderTheme
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The main screens, used the way a reader would: tap, type, open menus. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class ScreensTest {
    @get:Rule val ui = createComposeRule()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val viewModel by lazy { MainViewModel(app) }
    private val repo get() = NovelHoarderApp.getContainer(app).repository

    @Before fun addNovel() = runBlocking {
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        repo.insertBook(BookEntity("bk", "https://site/bk", "Lantern Road", "Author", "", null, null, "bk_2", 4, lastReadChapterNumber = 2))
        repo.insertChapters((1..4).map { n ->
            ChapterEntity("bk_$n", "bk", "$n", n, "The Quiet Mountain $n", "https://site/bk/$n",
                "Opening line of $n.\n\nMiddle line.\n\nLast line of $n.", hash = "$n")
        })
    }

    private fun waitFor(text: String) =
        ui.waitUntil(10_000) { ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    private fun assertCount(expected: Int, text: String) =
        assertEquals(text, expected, ui.onAllNodesWithText(text).fetchSemanticsNodes().size)

    private fun openReader() {
        ui.setContent { NovelHoarderTheme { ReaderScreen("bk", viewModel, initialChapterId = "bk_2", onBack = {}) } }
        waitFor("Middle line.")
    }

    @Test fun home_showsContinueReadingAndLibrarySummary() {
        app.getSharedPreferences("novel_hoarder_prefs", android.content.Context.MODE_PRIVATE)
            .edit().putLong("progress_at_bk", System.currentTimeMillis()).commit()
        var openedBookId: String? = null
        ui.setContent {
            NovelHoarderTheme {
                HomeScreen(
                    viewModel = viewModel,
                    onNavigateToScrape = {},
                    onNavigateToLibrary = {},
                    onOpenBook = { openedBookId = it }
                )
            }
        }
        waitFor("Continue reading")
        ui.onNodeWithText("Continue reading").assertIsDisplayed()
        ui.onAllNodesWithText("Lantern Road")[0].performClick()
        assertEquals("bk", openedBookId)
    }

    @Test fun updates_showsSingleCheckControlsWithoutDuplicateHeader() {
        ui.setContent {
            NovelHoarderTheme {
                UpdatesScreen(viewModel = viewModel, onOpenBook = {})
            }
        }
        waitFor("Check now")
        assertCount(0, "Updates")
        ui.onNodeWithText("Check now").assertIsDisplayed()
    }

    @Test fun addScreen_putsUrlAndDownloadFirst_andExpandsMoreOptions() {
        ui.setContent {
            NovelHoarderTheme {
                ScrapeScreen(viewModel = viewModel)
            }
        }
        waitFor("Download from a Link")
        ui.onNodeWithTag("scrape_url_input").assertIsDisplayed()
        ui.onNodeWithTag("scrape_start_btn").assertIsDisplayed()
        assertCount(0, "Novel Title (Optional)")
        ui.onNodeWithText("More options", substring = true).performClick()
        waitFor("Novel Title (Optional)")
        ui.onNodeWithTag("scrape_name_input").assertIsDisplayed()
    }

    @Test fun settings_showsUnifiedReaderThemePresets() {
        ui.setContent {
            NovelHoarderTheme {
                SettingsScreen(viewModel = viewModel, onBack = {}, onNavigateToPlugins = {})
            }
        }
        ui.onNodeWithTag("settings_list").performScrollToNode(hasText("Reader Theme"))
        ui.onNodeWithText("Reader Theme").assertIsDisplayed()
        ui.onNodeWithText("Charcoal").assertExists()
        ui.onNodeWithText("E-Ink").assertExists()
    }

    @Test fun library_menuNamesEveryAction_andSelectingCanBeCancelled() {
        ui.setContent { NovelHoarderTheme { LibraryScreen(viewModel, onOpenBook = {}, onNavigateToScrape = {}) } }
        waitFor("Lantern Road")
        ui.onNodeWithTag("library_menu").performClick()
        for (entry in listOf("Import EPUB or TXT", "Back up library", "Restore a backup", "Deleted items", "Theme", "Settings")) {
            ui.onNodeWithText(entry).assertIsDisplayed()
        }
        ui.onNodeWithText("Select novels").performClick()
        ui.onNodeWithText("Selected: 0").assertIsDisplayed()
        ui.onNodeWithText("Done").performClick()
        assertCount(0, "Selected: 0")
    }

    @Test fun sites_oneAddButton_noEmptyBox_andSearchSaysWhenNothingMatches() {
        val plugins = NovelHoarderApp.getContainer(app).pluginManager
        ui.setContent { NovelHoarderTheme { PluginManagementScreen(plugins, onBack = {}) } }
        waitFor("Built-in sites")
        assertCount(1, "Add site")
        assertCount(0, "My sites (0)")
        ui.onNodeWithText("Search your sites").performTextInput("zzz")
        waitFor("No installed site matches")
        ui.onNodeWithText("Add site").performClick()
        waitFor("Standard Novel Site")
    }

    @Test fun reader_findAndReplaceIsInTheMenu_notAboveTheChapter() {
        openReader()
        assertCount(0, "Find & Replace")
        ui.onNode(hasText("Middle line.", substring = true)).performTouchInput { click() }
        ui.onNodeWithContentDescription("More options").performClick()
        ui.onNodeWithTag("bulk_replace_menu_item").assertIsDisplayed()
    }

    @Test fun readerPanel_listsChapters_andOpensTheTappedOne() {
        openReader()
        ui.onNode(hasText("Middle line.", substring = true)).performTouchInput { click() }
        ui.onNodeWithContentDescription("Chapter Index").performClick()
        waitFor("The Quiet Mountain 4")
        ui.onNode(hasText("The Quiet Mountain 4", substring = true)).performClick()
        waitFor("Opening line of 4.")
    }
}
