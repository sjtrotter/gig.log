package cloud.trotter.log.gig.guard

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import cloud.trotter.log.gig.feature.bubble.notification.OfferPopUpText
import cloud.trotter.log.gig.feature.bubble.notification.OfferPopUpView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** #1254: both notification shapes keep Accept physically left and Decline right. */
class OfferNotificationButtonOrderGuardTest {
    private val androidNamespace = "http://schemas.android.com/apk/res/android"

    @Test
    fun `compact offer actions keep accept left and decline right`() {
        checkButtonRow("notif_offer_compact.xml")
    }

    @Test
    fun `expanded offer actions keep accept left and decline right`() {
        checkButtonRow("notif_offer_expanded.xml")
    }

    /**
     * DESIGN.md: no row holding text has a fixed height, Accept and Decline are at least 48 dp, each layout fits its
     * Android content cap ([OfferPopUpView.capDp]), and each row's minHeight holds its tallest text at the view's text
     * cap ([OfferPopUpText]), so large text never grows a row past the budget.
     */
    @Test
    fun `offer pop-up rows hold their text inside Android's height caps`() {
        val t = OfferPopUpText
        val collapsed = mapOf("notif_offer_hero" to t.HERO_COMPACT, "notif_offer_store" to t.STORE,
            "notif_offer_note" to t.NOTE, "notif_offer_countdown" to t.COUNTDOWN_COMPACT)
        val headsUp = mapOf("notif_offer_hero" to t.HERO_COMPACT, "notif_offer_profit" to t.FIGURE,
            "notif_offer_note" to t.NOTE, "notif_offer_countdown" to t.COUNTDOWN_COMPACT)
        val expanded = mapOf("notif_offer_store" to t.STORE, "notif_offer_countdown" to t.COUNTDOWN_EXPANDED,
            "notif_offer_left" to t.LEFT, "notif_offer_hero" to t.HERO_EXPANDED, "notif_offer_note" to t.NOTE,
            "notif_offer_rate_0" to t.RATE, "notif_offer_rate_1" to t.RATE, "notif_offer_rate_2" to t.RATE,
            "notif_offer_addon" to t.ADD_ON)
        checkBudget("notif_offer_collapsed.xml", OfferPopUpView.COLLAPSED, collapsed, actions = false)
        checkBudget("notif_offer_compact.xml", OfferPopUpView.HEADS_UP, headsUp, actions = true)
        checkBudget("notif_offer_expanded.xml", OfferPopUpView.EXPANDED, expanded, actions = true)
    }

    private fun checkBudget(name: String, view: OfferPopUpView, sizes: Map<String, Int>, actions: Boolean) {
        val elements = elements(name)
        val texts = setOf("TextView", "Chronometer")
        for (element in elements.filter { it.tagName in texts || hasDescendant(it, texts) }) {
            val height = attr(element, "layout_height")
            assertTrue("$name: ${element.tagName} ${attr(element, "id")} holds text at a fixed height $height",
                !height.endsWith("dp") && !height.endsWith("sp"))
        }
        val buttonIds = listOf("@+id/notif_btn_accept", "@+id/notif_btn_decline")
        if (actions) {
            for (id in buttonIds) {
                val button = elements.single { attr(it, "id") == id }
                assertTrue("$name: $id needs a minHeight of at least 48dp", dp(button, "minHeight") >= 48f)
            }
        } else {
            assertTrue("$name carries no actions", elements.none { attr(it, "id") in buttonIds })
        }
        val root = elements.first()
        val children = (0 until root.childNodes.length).map { root.childNodes.item(it) }.filterIsInstance<Element>()
        val vertical = attr(root, "orientation") == "vertical"
        val content = if (vertical) {
            children.sumOf { (dp(it, "layout_marginTop") + declaredHeight(it)).toDouble() }.toFloat()
        } else declaredHeight(root)
        val total = dp(root, "paddingTop") + dp(root, "paddingBottom") + content
        assertTrue("$name: $total dp at 100 % passes Android's ${view.capDp} dp cap", total <= view.capDp)
        val scale = OfferPopUpText.scale(Float.MAX_VALUE, view)
        val rows = if (vertical) children.filter { hasDescendant(it, texts) } else listOf(root)
        for (row in rows) {
            val views = (0 until row.childNodes.length).map { row.childNodes.item(it) }.filterIsInstance<Element>()
                .filter { it.tagName in texts && attr(it, "id") !in buttonIds }
            for (text in views) {
                val id = attr(text, "id").removePrefix("@+id/")
                val sp = sizes[id] ?: error("$name: $id has no size in OfferPopUpText")
                assertEquals("$name: $id must not add font padding", "false", attr(text, "includeFontPadding"))
                val line = sp * scale * OfferPopUpText.LINE_EM
                assertTrue("$name: $id needs $line dp at the text cap, its row holds ${dp(row, "minHeight")} dp",
                    line <= dp(row, "minHeight"))
            }
        }
    }

    /** The least height a view can take: its fixed or minimum height, or its tallest child's. */
    private fun declaredHeight(element: Element): Float {
        val children = (0 until element.childNodes.length).map { element.childNodes.item(it) }.filterIsInstance<Element>()
        val tallestChild = children.maxOfOrNull { declaredHeight(it) } ?: 0f
        return maxOf(dp(element, "layout_height"), dp(element, "minHeight"), tallestChild)
    }

    private fun attr(element: Element, name: String): String = element.getAttributeNS(androidNamespace, name)

    private fun dp(element: Element, name: String): Float =
        attr(element, name).takeIf { it.endsWith("dp") }?.removeSuffix("dp")?.toFloatOrNull() ?: 0f

    private fun hasDescendant(element: Element, tags: Set<String>): Boolean {
        val children = element.childNodes
        return (0 until children.length).map { children.item(it) }.filterIsInstance<Element>()
            .any { it.tagName in tags || hasDescendant(it, tags) }
    }

    private fun elements(name: String): List<Element> {
        val document = DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(File(RepoRoot.locate(), "app/src/main/res/layout/$name"))
        val nodes = document.getElementsByTagName("*")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun checkButtonRow(name: String) {
        val elements = elements(name)
        val message = "#1254 $name"
        val accepts = elements.filter { it.getAttributeNS(androidNamespace, "id") == "@+id/notif_btn_accept" }
        val declines = elements.filter { it.getAttributeNS(androidNamespace, "id") == "@+id/notif_btn_decline" }
        assertEquals("$message: Accept id must be unique", 1, accepts.size)
        assertEquals("$message: Decline id must be unique", 1, declines.size)
        val accept = accepts.single()
        val decline = declines.single()
        // Astra (PR #1256) P3: the id must still carry its own label and drawable, or a swapped label would
        // show "Decline" on the left while the tap accepts.
        assertEquals("$message: the Accept id must read Accept", "Accept", accept.getAttributeNS(androidNamespace, "text"))
        assertEquals("$message: the Decline id must read Decline", "Decline", decline.getAttributeNS(androidNamespace, "text"))
        assertEquals("$message: Accept keeps its drawable", "@drawable/notif_btn_accept", accept.getAttributeNS(androidNamespace, "background"))
        assertEquals("$message: Decline keeps its drawable", "@drawable/notif_btn_decline", decline.getAttributeNS(androidNamespace, "background"))
        assertSame("$message: actions must share a parent", accept.parentNode, decline.parentNode)
        val row = accept.parentNode as Element
        assertEquals("$message: actions must be in a LinearLayout", "LinearLayout", row.tagName)
        assertEquals("$message: actions must be horizontal", "horizontal", row.getAttributeNS(androidNamespace, "orientation"))
        assertEquals("$message: actions must stay physically LTR", "ltr", row.getAttributeNS(androidNamespace, "layoutDirection"))
        val children = row.childNodes
        val siblings = (0 until children.length).map { children.item(it) }
        assertTrue("$message: Accept must precede Decline", siblings.indexOf(accept) < siblings.indexOf(decline))
        val margin = decline.getAttributeNS(androidNamespace, "layout_marginStart")
        val marginDp = margin.takeIf { it.endsWith("dp") }?.removeSuffix("dp")?.toFloatOrNull()
        assertTrue("$message: Decline start margin must be at least 16dp", marginDp != null && marginDp >= 16f)
    }
}
