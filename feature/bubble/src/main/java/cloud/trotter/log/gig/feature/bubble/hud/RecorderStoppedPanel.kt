package cloud.trotter.log.gig.feature.bubble.hud

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cloud.trotter.log.gig.core.designsystem.theme.AppTheme

/** #917: the copy of the recorder alarm, resolved by the host (the strings live with the notification's). */
data class RecorderAlarm(val title: String, val body: String, val action: String)

/**
 * #917: the HUD while gig.log is not saving what it reads. It replaces every figure and offer action, in every mode:
 * a live-looking HUD over a stopped recorder is the stale value the bubble rules forbid.
 */
@Composable
internal fun RecorderStoppedPanel(alarm: RecorderAlarm, onRestart: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize().background(AppTheme.colors.bg).padding(horizontal = 24.dp, vertical = 32.dp)
            .testTag("hud.recorderStopped"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(alarm.title, style = MaterialTheme.typography.titleLarge, color = AppTheme.colors.bad)
        Text(alarm.body, style = MaterialTheme.typography.bodyLarge, color = AppTheme.colors.text)
        Button(onClick = onRestart, modifier = Modifier.heightIn(min = 48.dp).testTag("hud.recorderStopped.restart")) {
            Text(alarm.action)
        }
    }
}
