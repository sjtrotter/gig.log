package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.state.Platform
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #1342: the side-nav drawer is recognized only when its content container is the open drawer's tap-to-close
 * scrim. The container and the menu words are in the main window's tree with the drawer closed too, so a closed
 * frame must stay UNKNOWN and reach triage and the census. Every tree here is synthetic.
 */
class SideNavDrawerRecognitionTest {

    private fun intentOf(tree: UiNode): String? =
        TestRulesetFactory.screenRuleset.matchFirst(tree, platformWire = Platform.DoorDash.wire)?.intent

    private fun text(value: String) = UiNode(className = "android.widget.TextView", text = value)

    private fun menuOf(vararg labels: String) = UiNode(
        className = "android.view.View",
        children = listOf("Test D.", *labels).map(::text),
    )

    private fun mainWindow(
        scrimClickable: Boolean = false,
        scrimClickAction: Boolean = false,
        menu: UiNode = menuOf("Home", "Schedule", "Account", "Ratings", "Earnings", "Promos", "Preferences", "Help"),
        extra: List<UiNode> = emptyList(),
    ): UiNode {
        val content = UiNode(
            className = "android.widget.FrameLayout",
            viewIdResourceName = "com.doordash.driverapp:id/side_nav_content_container",
            isClickable = scrimClickable,
            hasClickAction = scrimClickAction,
            children = listOf(UiNode(className = "android.view.View")),
        )
        val drawer = UiNode(
            className = "android.widget.FrameLayout",
            viewIdResourceName = "com.doordash.driverapp:id/side_nav_container",
            children = listOf(UiNode(className = "androidx.compose.ui.platform.ComposeView", children = listOf(menu))),
        )
        return UiNode(className = "android.widget.FrameLayout", children = listOf(content, drawer) + extra).restoreParents()
    }

    private fun withOpenDrawer(tree: UiNode): UiNode {
        fun open(n: UiNode): UiNode = n.copy(
            isClickable = n.isClickable || n.viewIdResourceName?.endsWith("side_nav_content_container") == true,
            children = n.children.map(::open),
        )
        return open(tree).restoreParents()
    }

    @Test
    fun `a closed drawer's container and menu words stay UNKNOWN`() {
        assertNull(intentOf(mainWindow()))
    }

    @Test
    fun `a clickable scrim with the menu words is the drawer`() {
        assertEquals("side_nav_drawer", intentOf(mainWindow(scrimClickable = true)))
    }

    @Test
    fun `a scrim that only advertises the click action is the drawer`() {
        assertEquals("side_nav_drawer", intentOf(mainWindow(scrimClickAction = true)))
    }

    @Test
    fun `a clickable node other than the container does not open the drawer`() {
        val toolbarButton = UiNode(
            className = "android.widget.ImageButton",
            viewIdResourceName = "com.doordash.driverapp:id/side_menu_button",
            isClickable = true,
            hasClickAction = true,
        )
        assertNull(intentOf(mainWindow(extra = listOf(toolbarButton))))
    }

    @Test
    fun `an open scrim without the menu words is not the drawer`() {
        assertNull(intentOf(mainWindow(scrimClickable = true, menu = menuOf("Home", "Schedule", "Help"))))
    }

    @Test
    fun `a complete Compose offer over an open drawer is still the offer`() {
        val match = TestRulesetFactory.screenRuleset.matchFirst(
            withOpenDrawer(AddonCardTree.card()),
            platformWire = Platform.DoorDash.wire,
        )
        assertEquals("doordash.screen.offer_popup", match?.ruleId)
    }

    @Test
    fun `a partial Compose offer over an open drawer is given up to UNKNOWN`() {
        listOf(
            AddonCardTree.card(accept = false),
            AddonCardTree.card(route = "1 stop (1.5 mi) • 1 min"),
            AddonCardTree.card(pay = "$10.50"),
        ).forEachIndexed { i, card ->
            assertNull("partial card $i", intentOf(withOpenDrawer(card)))
        }
    }
}
