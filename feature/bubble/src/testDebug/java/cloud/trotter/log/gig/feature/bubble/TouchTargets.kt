package cloud.trotter.log.gig.feature.bubble

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue

/**
 * Hosts [content] without Compose's hit-test expansion. Compose stretches the touch bounds of any clickable smaller
 * than 48 dp, so with the default configuration every clickable passes a 48 dp touch check; without it, a control's
 * touch area is its own laid-out bounds.
 */
@Composable
internal fun WithoutTouchExpansion(content: @Composable () -> Unit) {
    val base = LocalViewConfiguration.current
    val strict = remember(base) {
        object : ViewConfiguration by base {
            override val minimumTouchTargetSize: DpSize get() = DpSize.Zero
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides strict, content = content)
}

internal fun SemanticsNodeInteraction.assertTouchAreaAtLeast(min: Dp = 48.dp): SemanticsNodeInteraction {
    val node = fetchSemanticsNode()
    val touch = node.touchBoundsInRoot
    val minPx = with(node.layoutInfo.density) { min.toPx() }
    assertTrue("touch area ${touch.width} x ${touch.height} px is under $min ($minPx px)",
        touch.width >= minPx - 0.5f && touch.height >= minPx - 0.5f)
    return this
}
