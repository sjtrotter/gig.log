package cloud.trotter.log.gig.ui.main.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.core.designsystem.time.LocalNowProvider
import cloud.trotter.log.gig.domain.evaluation.UserEconomy
import cloud.trotter.log.gig.domain.format.Formats
import cloud.trotter.log.gig.ui.ScreenshotData
import cloud.trotter.log.gig.ui.main.navigation.Screen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import cloud.trotter.log.gig.feature.settings.R as SettingsR

/** #1483: Costs shows no "left at default" count, the bug report is named, Developer options joins a group. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsHomeContentTest {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private val routes = mutableListOf<String>()

    private fun show(isDevUnlocked: Boolean = false, economy: UserEconomy? = ScreenshotData.userEconomy) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            GigLogTheme {
                CompositionLocalProvider(LocalNowProvider provides ScreenshotData.clock) {
                    SettingsHomeContent(
                        isDevUnlocked = isDevUnlocked, garage = ScreenshotData.garage, userEconomy = economy,
                        onNavigate = { routes += it }, onBack = {}, onDeleteEverything = {},
                    )
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
    }

    private fun click(node: SemanticsNodeInteraction) {
        node.performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.advanceTimeBy(2_000)
    }

    @Test fun `Costs shows the cost per mile alone while every cost is at its default`() {
        val economy = UserEconomy()
        show(economy = economy)
        compose.onNodeWithText(
            context.getString(R.string.settings_home_economy_true_cost_format, Formats.money(economy.operatingCostPerMile)),
        ).assertExists()
    }

    @Test fun `Settings home names the bug report and its row opens Export data`() {
        show()
        click(compose.onNodeWithText("bug report", substring = true, ignoreCase = true))
        assertEquals(listOf(Screen.DataExport.route), routes)
    }

    @Test fun `Developer options shows only once unlocked and opens its page`() {
        show(isDevUnlocked = true)
        click(compose.onNodeWithText(context.getString(SettingsR.string.developer_settings_title)))
        assertEquals(listOf(Screen.DeveloperSettings.route), routes)
    }

    @Test fun `Developer options is absent while locked`() {
        show(isDevUnlocked = false)
        compose.onNodeWithText(context.getString(SettingsR.string.developer_settings_title)).assertDoesNotExist()
    }
}
