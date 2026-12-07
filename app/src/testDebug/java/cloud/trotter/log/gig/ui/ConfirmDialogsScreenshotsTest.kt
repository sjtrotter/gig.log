package cloud.trotter.log.gig.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.feature.settings.DataExportContent
import cloud.trotter.log.gig.feature.settings.DataExportViewModel
import cloud.trotter.log.gig.feature.settings.ReviewDeleteDialog
import cloud.trotter.log.gig.ui.main.settings.CostsResetDialog
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import cloud.trotter.log.gig.feature.settings.R as SettingsR

/**
 * #1449's confirmations for PR CI's screenshots (#1463's procedure, [renderShot]): the steps with a lasting effect,
 * Costs' reset, deleting a screen review and replacing an earlier export, in light and dark.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = RobolectricDeviceQualifiers.Pixel7)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalRoborazziApi::class)
class ConfirmDialogsScreenshotsTest(private val theme: String) {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()

    @Test fun costsReset() = shot("settings/costs-reset-confirm", R.string.economy_settings_reset_confirmation) {
        CostsResetDialog(enabled = true, onConfirm = {}, onDismiss = {})
    }

    @Test fun reviewDelete() = shot("settings/census-review-delete-confirm", SettingsR.string.census_review_screen_delete_confirmation) {
        ReviewDeleteDialog(onConfirm = {}, onDismiss = {})
    }

    @Test fun exportReplace() = shot("settings/export-replace-confirm", SettingsR.string.data_export_replace_title) {
        DataExportContent(
            state = DataExportViewModel.ExportState.ConfirmReplace(listOf("deliveries.csv", "summary.csv")),
            logState = DataExportViewModel.LogExportState.Idle,
            onExportCsv = {}, onExportLog = {}, onConfirmReplace = {}, onCancelReplace = {},
            onConfirmLogReplace = {}, onCancelLogReplace = {}, onBack = {},
        )
    }

    private fun shot(path: String, @StringRes expect: Int, content: @Composable () -> Unit) =
        compose.renderShot(theme, path, window = true, assertion = {
            compose.onAllNodesWithText(context.getString(expect))[0].assertExists()
        }, content = content)

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf<Any>("light"), arrayOf<Any>("dark"))
    }
}
