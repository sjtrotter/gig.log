package cloud.trotter.log.gig.guard

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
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

    /** DESIGN.md: no row holding sp text has a fixed height, and Accept and Decline are at least 48 dp tall. */
    @Test
    fun `offer pop-up rows grow with their text and the actions are 48 dp`() {
        for (name in listOf("notif_offer_compact.xml", "notif_offer_expanded.xml")) {
            val elements = elements(name)
            val texts = setOf("TextView", "Chronometer")
            for (element in elements.filter { it.tagName in texts || hasDescendant(it, texts) }) {
                val height = element.getAttributeNS(androidNamespace, "layout_height")
                assertTrue("$name: ${element.tagName} ${element.getAttributeNS(androidNamespace, "id")} holds text " +
                    "at a fixed height $height", !height.endsWith("dp") && !height.endsWith("sp"))
            }
            for (id in listOf("@+id/notif_btn_accept", "@+id/notif_btn_decline")) {
                val button = elements.single { it.getAttributeNS(androidNamespace, "id") == id }
                val minHeight = button.getAttributeNS(androidNamespace, "minHeight").removeSuffix("dp").toFloatOrNull()
                assertTrue("$name: $id needs a minHeight of at least 48dp", minHeight != null && minHeight >= 48f)
            }
        }
    }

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
