package cloud.trotter.log.gig.ui.main.settings

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.feature.settings.DataExportContent
import cloud.trotter.log.gig.feature.settings.DataExportViewModel.ExportState
import cloud.trotter.log.gig.feature.settings.DataExportViewModel.LogExportState
import cloud.trotter.log.gig.feature.settings.ExportFailure
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import cloud.trotter.log.gig.core.designsystem.R as DesignR
import cloud.trotter.log.gig.feature.settings.R as SettingsR

/**
 * #1448: a failed export says which step failed in plain words, with no exception name, and its Retry opens that
 * export's folder picker again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DataExportScreenTest {
    @get:Rule val compose = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private var csvPicks = 0
    private var logPicks = 0

    private fun show(state: ExportState, logState: LogExportState) {
        compose.setContent {
            GigLogTheme {
                DataExportContent(
                    state = state, logState = logState,
                    onExportCsv = { csvPicks++ }, onExportLog = { logPicks++ }, onBack = {},
                )
            }
        }
    }

    @Test fun `failed exports offer recovery in plain words`() {
        show(ExportState.Error(ExportFailure.READ), LogExportState.Error(ExportFailure.WRITE))

        compose.onNodeWithText(context.getString(SettingsR.string.data_export_csv_failed_read)).assertExists()
        compose.onNodeWithText(context.getString(SettingsR.string.data_export_log_failed_write)).assertExists()
        compose.onAllNodesWithText("Exception", substring = true).assertCountEquals(0)

        val retry = compose.onAllNodesWithText(context.getString(DesignR.string.app_retry))
        retry.assertCountEquals(2)
        retry[0].performScrollTo().performClick()
        assertEquals(1, csvPicks)
        retry[1].performScrollTo().performClick()
        assertEquals(1, logPicks)
    }

    @Test fun `a failed write names the folder and a failed log read names the log`() {
        show(ExportState.Error(ExportFailure.WRITE), LogExportState.Error(ExportFailure.READ))

        compose.onNodeWithText(context.getString(SettingsR.string.data_export_csv_failed_write)).assertExists()
        compose.onNodeWithText(context.getString(SettingsR.string.data_export_log_failed_read)).assertExists()
    }
}
