package cloud.trotter.log.gig.ui.main.setup.permissions

import android.provider.Settings
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import cloud.trotter.log.gig.R
import cloud.trotter.log.gig.core.designsystem.theme.GigLogTheme
import cloud.trotter.log.gig.domain.capability.ConsentReceipt
import cloud.trotter.log.gig.domain.settings.EventReceiptConsent
import cloud.trotter.log.gig.domain.settings.EventReceiptPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #1448 over #1457: a runtime permission refused for good names the Android setting that holds it, and its button
 * opens that settings page for this app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PermissionSettingsRouteTest {
    @get:Rule val compose = createComposeRule()

    private val app = RuntimeEnvironment.getApplication()

    private class AllowedPrefs : EventReceiptPreferences {
        override val consent: StateFlow<EventReceiptConsent?> = MutableStateFlow(EventReceiptConsent.ALLOWED)
        override val receipt = MutableStateFlow<ConsentReceipt?>(null)
        override suspend fun set(consent: EventReceiptConsent): Boolean = error("unused")
    }

    private fun showRefused(type: PermissionType, poll: OsPermissionPoll) {
        val vm = PermissionsViewModel({ poll }, AllowedPrefs(), isDebugBuild = false, PermissionDeferrals())
        vm.onRequestResult(type, granted = false, showRationale = false)
        compose.setContent {
            GigLogTheme { PermissionsBottomSheet(onClosed = {}, onOpenPrivacy = {}, viewModel = vm) }
        }
        compose.waitForIdle()
    }

    @Test fun `location refused for good opens the app's settings page`() {
        showRefused(
            PermissionType.Location,
            OsPermissionPoll(accessibility = true, notificationListener = true, postNotifications = true, bubbles = true),
        )
        compose.onNodeWithText(app.getString(R.string.perm_settings_route_location)).assertExists()
        compose.onNodeWithText(app.getString(R.string.perm_action_open_app_settings)).performScrollTo().performClick()

        val intent = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:${app.packageName}", intent.dataString)
    }

    @Test fun `notifications refused for good open the app's notification settings`() {
        showRefused(
            PermissionType.PostNotifications,
            OsPermissionPoll(accessibility = true, notificationListener = true, location = true, bubbles = true),
        )
        compose.onNodeWithText(app.getString(R.string.perm_settings_route_post_notif)).assertExists()
        compose.onNodeWithText(app.getString(R.string.perm_action_open_notification_settings))
            .performScrollTo().performClick()

        val intent = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(app.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }
}
