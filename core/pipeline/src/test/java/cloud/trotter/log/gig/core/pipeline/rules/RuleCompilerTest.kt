package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.state.IdleSurface
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.notification.RawNotificationData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Unit tests for [RuleCompiler] predicate compilation.
 *
 * Each test compiles a predicate from a JSON snippet and verifies it returns the
 * expected boolean for specific inputs. Most inputs are constructed inline; production surface markers are pinned against generated assets.
 */
class RuleCompilerTest {

    @Test
    fun `quoteBasis declaration is load validated in inherited and branch-local parses`() {
        for (spec in listOf("\"total\"", "\"incremental\"", "\"addon\"",
            """{"find":{"hasText":"incremental"},"read":"text"}""")) {
            val parse = """"parse":{"as":"offer","fields":{
                "payAmount":{"literal":10.5},"distance":{"literal":1.5},
                "timeToCompleteMinutes":{"literal":1},"quoteBasis":$spec,"offerScope":"add_on"
            }}"""
            for (body in listOf("$parse,\"branches\":[{}]", "\"branches\":[{$parse}]")) {
                val rules = RuleCompiler.compileRules<UiNode>(
                    parseJson("""[{"id":"test.screen.offer","priority":10,$body}]""").jsonArray,
                    RuleContext.SCREEN,
                )
                assertEquals(if (spec == "\"total\"" || spec == "\"incremental\"") 1 else 0, rules.size)
            }
        }
    }

    @Test
    fun `distanceBasis declaration is load validated (#1729)`() {
        for (spec in listOf("\"whole_trip\"", "\"delivery_leg\"", "{\"literal\":\"delivery_leg\"}", "\"sideways\"")) {
            val parse = """"parse":{"as":"offer","fields":{
                "payAmount":{"literal":10.5},"distance":{"literal":1.5},"distanceBasis":$spec
            }}"""
            val rules = RuleCompiler.compileRules<UiNode>(
                parseJson("""[{"id":"test.screen.offer","priority":10,$parse,"branches":[{}]}]""").jsonArray,
                RuleContext.SCREEN,
            )
            assertEquals(spec, if ("sideways" in spec) 0 else 1, rules.size)
        }
    }

    @Test
    fun `incremental quote requires add-on scope while total needs no scope`() {
        for (objectForm in listOf(false, true)) {
            fun literal(value: String) = if (objectForm) """{"literal":"$value"}""" else "\"$value\""
            for ((basis, scope, count) in listOf(
                Triple("incremental", null, 0), Triple("incremental", "standalone", 0),
                Triple("incremental", "add_on", 1), Triple("total", null, 1),
            )) {
                val scopeField = scope?.let { ",\"offerScope\":${literal(it)}" } ?: ""
                val parse = """"parse":{"as":"offer","fields":{
                    "payAmount":{"literal":10.5},"distance":{"literal":1.5},
                    "timeToCompleteMinutes":{"literal":1},"quoteBasis":${literal(basis)}$scopeField
                }}"""
                for (body in listOf("$parse,\"branches\":[{}]", "\"branches\":[{$parse}]")) {
                    val rules = RuleCompiler.compileRules<UiNode>(
                        parseJson("""[{"id":"test.screen.offer","priority":10,$body}]""").jsonArray,
                        RuleContext.SCREEN,
                    )
                    assertEquals("$basis / $scope / object=$objectForm", count, rules.size)
                }
            }
        }
    }

    @Test
    fun `offerScope declaration is load validated in inherited and branch-local parses`() {
        for (value in listOf("standalone", "add_on", "bogus")) {
            val parse = """"parse":{"as":"offer","fields":{
                "payAmount":{"literal":10.5},"distance":{"literal":1.5},
                "timeToCompleteMinutes":{"literal":1},"offerScope":{"literal":"$value"}
            }}"""
            for (body in listOf("$parse,\"branches\":[{}]", "\"branches\":[{$parse}]")) {
                // #1119 slice 1: a sensitive rule propagates the declaration error instead of isolating it.
                val source = """[{"id":"test.sensitive.offer","priority":10,$body}]"""
                if (value == "bogus") {
                    val failure = try {
                        RuleCompiler.compileRules<UiNode>(parseJson(source).jsonArray, RuleContext.SCREEN)
                        null
                    } catch (e: RuleCompileException) {
                        e
                    }
                    assertTrue("invalid scope must fail loudly", failure?.message?.contains("offerScope") == true)
                    assertTrue(failure?.message?.contains("bogus") == true)
                } else {
                    val rules = RuleCompiler.compileRules<UiNode>(parseJson(source).jsonArray, RuleContext.SCREEN)
                    assertEquals(1, rules.size)
                }
            }
        }
    }

    @Test
    fun `idleSurface compiles on rules and branches and reaches match results`() {
        val state = """"state":{"flow":"idle","idleSurface":"no_orders"}"""
        for (body in listOf(
            state,
            "$state,\"branches\":[{}]",
            "\"branches\":[{$state}]",
            """"state":{"flow":"idle"},"branches":[{"state":{"idleSurface":"no_orders"}}]""",
            """"state":{"flow":"post:task"},"branches":[{$state}]""",
        )) {
            val rules = RuleCompiler.compileRules<UiNode>(
                parseJson("""[{"id":"test.screen.idle","priority":10,$body}]""").jsonArray,
                RuleContext.SCREEN,
            )
            assertEquals(IdleSurface.NO_ORDERS, rules.single().branches.single().idleSurface)
            assertEquals(IdleSurface.NO_ORDERS, Ruleset(rules).matchFirst(node())?.idleSurface)
        }
        assertNull(RuleCompiler.parseStateBlock(json("flow" to "idle"), "r").idleSurface)
    }

    @Test
    fun `unknown idleSurface or a non idle resolved flow rejects the whole file`() {
        val invalidStates = listOf(
            """{"flow":"idle","idleSurface":"empty"}""",
            """{"idleSurface":"no_orders"}""",
            """{"flow":"post:task","idleSurface":"no_orders"}""",
        )
        val bodies = invalidStates.flatMap { state ->
            listOf("\"state\":$state", "\"branches\":[{\"state\":$state}]")
        } + """"state":{"flow":"idle","idleSurface":"no_orders"},"branches":[{"state":{"flow":"post:task"}}]"""
        for (body in bodies) {
            val failure = try {
                RuleCompiler.compileRules<UiNode>(parseJson("""[
                    {"id":"test.screen.valid","priority":1},
                    {"id":"test.screen.invalid","priority":10,$body}
                ]""").jsonArray, RuleContext.SCREEN)
                null
            } catch (e: RuleCompileException) {
                e
            }
            assertTrue("$body must reject the file loudly", failure?.message?.contains("idleSurface") == true)
            assertFalse("surface failures cannot be isolated", failure?.isolable ?: true)
        }
    }

    @Test
    fun `generated DoorDash only marks waiting for offer as no orders`() {
        var root = File(".").absoluteFile.normalize()
        while (!File(root, "settings.gradle.kts").isFile) {
            root = root.parentFile ?: error("Could not locate repo root")
        }
        val asset = File(root, "core/pipeline/build/generated/assets/importMatchersRules/rules/doordash.json")
        val screens = Json.parseToJsonElement(asset.readText()).jsonObject.getValue("screens").jsonArray
        val rules = RuleCompiler.compileRules<UiNode>(screens, RuleContext.SCREEN, "doordash")
        // #1669: the card branch marks no orders; the card-less 8.107.10 branch declares no idle surface.
        assertEquals(
            listOf(IdleSurface.NO_ORDERS, null),
            rules.single { it.id == "doordash.screen.waiting_for_offer" }.branches.map { it.idleSurface },
        )
        assertTrue(rules.single { it.id == "doordash.screen.navigation_generic" }.branches
            .all { it.idleSurface == null })
        assertEquals(setOf("doordash.screen.waiting_for_offer"), rules.filter { rule ->
            rule.branches.any { it.idleSurface != null }
        }.map { it.id }.toSet())
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun raw(
        title: String? = null,
        text: String? = null,
        bigText: String? = null,
        tickerText: String? = null,
    ) = RawNotificationData(
        title = title, text = text, bigText = bigText, tickerText = tickerText,
        packageName = "com.doordash.driverapp", postTime = 0L, isClearable = false,
    )

    private fun node(
        viewId: String? = null,
        text: String? = null,
        contentDescription: String? = null,
        className: String? = null,
        isClickable: Boolean = false,
        isEnabled: Boolean = false,
        isChecked: Int = 0,
    ) = UiNode(
        viewIdResourceName = viewId,
        text = text,
        contentDescription = contentDescription,
        className = className,
        isClickable = isClickable,
        isEnabled = isEnabled,
        isChecked = isChecked,
    )

    private fun tree(vararg children: UiNode, text: String? = null): UiNode {
        val root = UiNode(text = text, children = children.toMutableList())
        root.restoreParents()
        return root
    }

    private fun json(vararg pairs: Pair<String, Any>) = JsonObject(
        pairs.associate { (k, v) ->
            k to when (v) {
                is String -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                is Int -> JsonPrimitive(v)
                else -> throw IllegalArgumentException("Unsupported type: ${v::class}")
            }
        }
    )

    private fun parseJson(s: String) = Json.parseToJsonElement(s)

    // =========================================================================
    // parseStateBlock — offerSurface (#1104/#1114)

    @Test
    fun `parseStateBlock reads offerSurface and rejects an unknown value`() {
        val ok = RuleCompiler.parseStateBlock(
            json("flow" to "offer:presented", "modeHint" to "online", "offerSurface" to "decline_confirm"), "r",
        )
        assertEquals(cloud.trotter.log.gig.domain.state.OfferSurface.DECLINE_CONFIRM, ok.offerSurface)
        assertNull(RuleCompiler.parseStateBlock(json("flow" to "offer:presented"), "r").offerSurface)
        var thrown: RuleCompileException? = null
        try {
            RuleCompiler.parseStateBlock(json("offerSurface" to "decline_sheet"), "r")
        } catch (e: RuleCompileException) {
            thrown = e
        }
        assertTrue("unknown offerSurface must fail rule load", thrown?.message?.contains("offerSurface") == true)
    }

    @Test
    fun `presentationIdentity accepts only the supported literal declarations`() {
        for (identity in listOf("store", "economics")) {
            RuleCompiler.validatePresentationIdentity(json("literal" to identity), "test.screen.offer")
            // fable review F5: the bare-string constant form (what the draft tool emits) is accepted too.
            RuleCompiler.validatePresentationIdentity(JsonPrimitive(identity), "test.screen.offer")
        }
    }

    @Test
    fun `unknown or non-literal presentationIdentity throws an isolable named rejection`() {
        val specs = listOf(
            """{"literal":"bogus"}""",
            """{"find":{"hasIdSuffix":"identity"},"read":"text"}""",
            JsonPrimitive("bogus").toString(), // bare form, unknown value
            """{"literal":null}""",
            """{"literal":["store"]}""",
        )
        for (spec in specs) {
            var thrown: RuleCompileException? = null
            try {
                RuleCompiler.validatePresentationIdentity(parseJson(spec), "test.screen.offer")
            } catch (e: RuleCompileException) {
                thrown = e
            }
            assertTrue("$spec must fail with an isolable rejection", thrown?.isolable == true)
            assertTrue(thrown?.message?.contains("presentationIdentity") == true)
            assertTrue(thrown?.message?.contains("test.screen.offer") == true)
            assertTrue(thrown?.message?.contains("supported: store, economics") == true)
        }
    }

    @Test
    fun `rule compilation validates the effective presentationIdentity declaration`() {
        for (spec in listOf("""{"literal":"store"}""", """{"literal":"economics"}""",
            """{"literal":"bogus"}""", """{"find":{"hasText":"store"},"read":"text"}""")) {
            // Exercise both rule-level inherited parse and a branch-local parse.
            val parse = """"parse":{"as":"offer","fields":{
                "payAmount":{"literal":23.20},"distance":{"literal":3.2},
                "timeToCompleteMinutes":{"literal":20},"presentationIdentity":$spec
            }}"""
            for (body in listOf("$parse,\"branches\":[{}]", "\"branches\":[{$parse}]")) {
                val rules = RuleCompiler.compileRules<UiNode>(
                    parseJson("""[{"id":"test.screen.offer","priority":10,$body}]""").jsonArray,
                    RuleContext.SCREEN,
                )
                val valid = spec == """{"literal":"store"}""" || spec == """{"literal":"economics"}"""
                assertEquals("bad declarations must be rejected during load", if (valid) 1 else 0, rules.size)
            }
        }
    }

    // compileNodePred — hasAnyTextStartsWith (#1114)

    @Test
    fun `hasAnyTextStartsWith matches a prefix on any descendant text and is case-insensitive`() {
        val pred = RuleCompiler.compileNodePred(json("hasAnyTextStartsWith" to "Guaranteed earnings for completing the offer."))
        val body = tree(
            node(text = "\$14.75"),
            node(text = "guaranteed EARNINGS for completing the offer. Items may be added before checkout."),
        )
        assertTrue(pred(body))
        val other = tree(node(text = "\$14.75"), node(text = "Earnings for completing the offer."))
        assertFalse(pred(other))
        assertFalse(pred(tree()))
    }

    @Test
    fun `hasAnyTextMatchesRegex matches a regex on any descendant text`() {
        val pred = RuleCompiler.compileNodePred(json("hasAnyTextMatchesRegex" to "^\\d+ stops? \\("))
        assertTrue(pred(tree(node(text = "2 stops (8.5 mi) • 45 min"))))
        assertFalse(pred(tree(node(text = "H-E-B"), node(text = "Customer dropoff"))))
        assertFalse(pred(tree()))
    }

    // compileNodePred — ID predicates
    // =========================================================================

    @Test
    fun `hasIdSuffix matches by suffix`() {
        val pred = RuleCompiler.compileNodePred(json("hasIdSuffix" to "accept_button"))
        assertTrue(pred(node(viewId = "com.example:id/accept_button")))
        assertFalse(pred(node(viewId = "com.example:id/decline_button")))
    }

    @Test
    fun `hasIdSuffix is case insensitive`() {
        val pred = RuleCompiler.compileNodePred(json("hasIdSuffix" to "Accept_Button"))
        assertTrue(pred(node(viewId = "com.example:id/accept_button")))
    }

    @Test
    fun `hasIdSuffix returns false for null viewId`() {
        val pred = RuleCompiler.compileNodePred(json("hasIdSuffix" to "accept_button"))
        assertFalse(pred(node(viewId = null)))
    }

    @Test
    fun `hasIdExact requires exact match`() {
        val pred = RuleCompiler.compileNodePred(json("hasIdExact" to "com.example:id/btn"))
        assertTrue(pred(node(viewId = "com.example:id/btn")))
        assertFalse(pred(node(viewId = "com.example:id/btn_extra")))
        assertFalse(pred(node(viewId = null)))
    }

    @Test
    fun `hasIdContaining matches substring in viewId`() {
        val pred = RuleCompiler.compileNodePred(json("hasIdContaining" to "action"))
        assertTrue(pred(node(viewId = "com.example:id/primary_action_button")))
        assertFalse(pred(node(viewId = "com.example:id/accept_button")))
    }

    @Test
    fun `hasNoId matches null or blank viewId`() {
        // #1147 review X3: an unquoted JSON boolean — the quoted "true" this used to pass is now a compile error.
        val pred = RuleCompiler.compileNodePred(Json.parseToJsonElement("""{"hasNoId": true}"""))
        assertTrue(pred(node(viewId = null)))
        assertTrue(pred(node(viewId = "")))
        assertFalse(pred(node(viewId = "some:id/btn")))
    }

    // =========================================================================
    // compileNodePred — text predicates
    // =========================================================================

    @Test
    fun `hasText matches exact text case-insensitively`() {
        val pred = RuleCompiler.compileNodePred(json("hasText" to "Accept"))
        assertTrue(pred(node(text = "Accept")))
        assertTrue(pred(node(text = "ACCEPT")))
        assertTrue(pred(node(text = "accept")))
        // hasText is equals (not contains), so partial match fails
        assertFalse(pred(node(text = "Accept offer")))
        assertFalse(pred(node(text = null)))
    }

    @Test
    fun `hasTextCaseSensitive is exact and case-sensitive`() {
        val pred = RuleCompiler.compileNodePred(json("hasTextCaseSensitive" to "Accept"))
        assertTrue(pred(node(text = "Accept")))
        assertFalse(pred(node(text = "ACCEPT")))
        assertFalse(pred(node(text = "accept")))
    }

    @Test
    fun `hasTextContaining matches substring case-insensitively`() {
        val pred = RuleCompiler.compileNodePred(json("hasTextContaining" to "Decline"))
        assertTrue(pred(node(text = "Decline offer")))
        assertTrue(pred(node(text = "decline offer")))
        assertFalse(pred(node(text = "Accept")))
        assertFalse(pred(node(text = null)))
    }

    @Test
    fun `hasTextStartsWith matches prefix case-insensitively`() {
        val pred = RuleCompiler.compileNodePred(json("hasTextStartsWith" to "Arrived"))
        assertTrue(pred(node(text = "Arrived at store")))
        assertTrue(pred(node(text = "arrived")))
        assertFalse(pred(node(text = "You Arrived")))
        assertFalse(pred(node(text = null)))
    }

    @Test
    fun `hasTextMatchesRegex uses compiled regex`() {
        val pred = RuleCompiler.compileNodePred(parseJson("""{"hasTextMatchesRegex": "\\d{1,2}/\\d{1,2}"}"""))
        assertTrue(pred(node(text = "Delivered at 4/26")))
        assertFalse(pred(node(text = "No date here")))
        assertFalse(pred(node(text = null)))
    }

    @Test
    fun `hasAnyText matches text on the node itself`() {
        val pred = RuleCompiler.compileNodePred(json("hasAnyText" to "Decline offer"))
        assertTrue(pred(node(text = "Decline offer")))
        assertTrue(pred(node(text = "decline offer")))
        assertFalse(pred(node(text = "Decline")))
    }

    @Test
    fun `hasAnyText matches text on a direct child`() {
        // The DoorDash confirm-decline regression: outer Button has no text,
        // child TextView carries "Decline offer". hasText fails; hasAnyText must succeed.
        val pred = RuleCompiler.compileNodePred(json("hasAnyText" to "Decline offer"))
        val confirmDeclineButton = tree(
            node(text = "Decline offer", className = "android.widget.TextView"),
        ).copy(isClickable = true, className = "android.widget.Button")
        assertTrue(pred(confirmDeclineButton))
    }

    @Test
    fun `hasAnyText matches text on a deeper descendant`() {
        val pred = RuleCompiler.compileNodePred(json("hasAnyText" to "Arrived at store"))
        val wrapper = tree(tree(node(text = "Arrived at store")))
        assertTrue(pred(wrapper))
    }

    @Test
    fun `hasAnyText matches contentDescription anywhere in the tree`() {
        val pred = RuleCompiler.compileNodePred(json("hasAnyText" to "Submit"))
        val root = tree(node(contentDescription = "Submit"))
        assertTrue(pred(root))
    }

    @Test
    fun `hasAnyText returns false when text is absent throughout the tree`() {
        val pred = RuleCompiler.compileNodePred(json("hasAnyText" to "Decline offer"))
        val root = tree(node(text = "Accept"), node(text = "Cancel"))
        assertFalse(pred(root))
        assertFalse(pred(node(text = null)))
    }

    // =========================================================================
    // compileNodePred — content description & class predicates
    // =========================================================================

    @Test
    fun `hasDesc matches content description case-insensitively`() {
        val pred = RuleCompiler.compileNodePred(json("hasDesc" to "close"))
        assertTrue(pred(node(contentDescription = "Close")))
        assertFalse(pred(node(contentDescription = "Open")))
    }

    @Test
    fun `hasPrecedingSiblingText matches the value node of a label-value pair`() {
        val pred = RuleCompiler.compileNodePred(json("hasPrecedingSiblingText" to "Building Name"))
        val label = node(text = "Building Name")
        val value = node(text = "Maple Court Apartments")
        val other = node(text = "Leave it at the door")
        val root = tree(node(text = "Apt/Suite"), node(text = "704"), label, value, other)
        val kids = root.children

        assertTrue("value node follows the label", pred(kids[3]))
        assertFalse("the label itself never matches", pred(kids[2]))
        assertFalse("an unrelated later sibling never matches", pred(kids[4]))
        assertFalse("a node before the label never matches", pred(kids[1]))
        // Case-insensitive on the label, like every other text predicate.
        assertTrue(
            pred(
                tree(node(text = "BUILDING NAME"), node(text = "X")).children[1],
            ),
        )
    }

    @Test
    fun `hasPrecedingSiblingText resolves the sibling by reference, not structural equality`() {
        // #860 teeth: UiNode.equals compares identity FIELDS, not object identity, so
        // two equal-but-distinct siblings are `==`. A List.indexOf-based lookup would
        // resolve BOTH to the first one's index — the node actually following the label
        // would then read the wrong predecessor and silently fail to mask (an UNDER-mask
        // on a privacy control). The compiler walks by reference (`it === node`) for
        // exactly this shape; swapping it back to indexOf turns this test RED.
        val pred = RuleCompiler.compileNodePred(json("hasPrecedingSiblingText" to "Building Name"))
        val first = node(text = "Maple Court Apartments")
        val second = node(text = "Maple Court Apartments")
        assertTrue("precondition: the two nodes are structurally equal", first == second)
        assertFalse("precondition: but distinct instances", first === second)

        val kids = tree(first, node(text = "Building Name"), second).children

        assertTrue("the node that actually follows the label matches", pred(kids[2]))
        assertFalse("its structural twin, which does NOT follow the label, must not", pred(kids[0]))
    }

    @Test
    fun `hasPrecedingSiblingText does not match the first child or a parentless node`() {
        val pred = RuleCompiler.compileNodePred(json("hasPrecedingSiblingText" to "Building Name"))
        // First child: no preceding sibling.
        assertFalse(pred(tree(node(text = "Maple Court Apartments")).children[0]))
        // Parentless (no restoreParents) — fail-closed, no crash.
        assertFalse(pred(node(text = "Maple Court Apartments")))
    }

    @Test
    fun `hasFollowingSiblingTextMatchesRegex matches the line-1 node of an id-less address block`() {
        // #886: the drop-off card's address block is `<line 1><line 2>` with NO label and
        // no ids. Line 1 is a street line OR (business/venue destination) the venue NAME —
        // free-form text with no shape of its own. The city/ST/ZIP line BELOW it is the
        // only stable handle, so the anchor points forward.
        val pred = RuleCompiler.compileNodePred(
            json("hasFollowingSiblingTextMatchesRegex" to """[,\s][A-Za-z]{2},?\s{1,4}\d{5}"""),
        )
        val venue = node(text = "Sample Family Medical and Urgent Care")
        val street = node(text = "742 Sample Hollow Way")
        val cityStateZip = node(text = "San Antonio, TX 78260, USA")
        val instruction = node(text = "Leave it at the door")
        val kids = tree(venue, cityStateZip, instruction, street).children

        assertTrue("the venue line above the city/ST/ZIP line matches", pred(kids[0]))
        assertFalse("the city/ST/ZIP line itself never matches", pred(kids[1]))
        assertFalse("an unrelated node whose next sibling is a street line does not", pred(kids[2]))
        assertFalse("the LAST child has no following sibling", pred(kids[3]))
        // The same predicate covers the numeric street form (defense in depth).
        assertTrue(pred(tree(street, cityStateZip).children[0]))
        // Zip-less sibling → no match (the anchor is the state+ZIP shape, not "a sibling").
        assertFalse(pred(tree(venue, node(text = "Hand it to customer")).children[0]))
    }

    @Test
    fun `hasFollowingSiblingTextMatchesRegex resolves the sibling by reference, not structural equality`() {
        // #886, mirroring the #860 teeth: UiNode.equals compares identity FIELDS, so two
        // equal-but-distinct siblings are `==`. A List.indexOf lookup would resolve BOTH to
        // the first one's index, and the node actually sitting above the address line would
        // read the wrong successor and silently fail to mask (an UNDER-mask on a privacy
        // control). Swapping the compiler back to indexOf turns this RED.
        val pred = RuleCompiler.compileNodePred(
            json("hasFollowingSiblingTextMatchesRegex" to """[,\s][A-Za-z]{2},?\s{1,4}\d{5}"""),
        )
        val first = node(text = "Sample Family Medical and Urgent Care")
        val second = node(text = "Sample Family Medical and Urgent Care")
        assertTrue("precondition: the two nodes are structurally equal", first == second)
        assertFalse("precondition: but distinct instances", first === second)

        val kids = tree(first, node(text = "Hand it to customer"), second, node(text = "San Antonio, TX 78260, USA")).children

        assertTrue("the node that actually precedes the address line matches", pred(kids[2]))
        assertFalse("its structural twin, which does NOT, must not", pred(kids[0]))
    }

    @Test
    fun `hasFollowingSiblingTextMatchesRegex does not match the last child or a parentless node`() {
        val pred = RuleCompiler.compileNodePred(
            json("hasFollowingSiblingTextMatchesRegex" to """[,\s][A-Za-z]{2},?\s{1,4}\d{5}"""),
        )
        // Only child: no following sibling.
        assertFalse(pred(tree(node(text = "Sample Family Medical")).children[0]))
        // Parentless (no restoreParents) — fail-closed, no crash.
        assertFalse(pred(node(text = "Sample Family Medical")))
    }

    @Test
    fun `hasFollowingSiblingTextMatchesRegex rejects an RE2-unsupported pattern at compile time`() {
        // The new predicate routes through the SAME RegexSafety seam as hasTextMatchesRegex.
        // #1053: a nested-unbounded shape is no longer a rejection (RE2J cannot backtrack); what is
        // rejected is a construct the linear-time engine does not have.
        try {
            RuleCompiler.compileNodePred(json("hasFollowingSiblingTextMatchesRegex" to "(?!a)b"))
            throw AssertionError("expected a RuleCompileException for a lookaround pattern")
        } catch (e: RuleCompileException) {
            assertTrue(e.message!!.isNotBlank())
        }
    }

    @Test
    fun `hasClassNameEndsWith matches class suffix`() {
        val pred = RuleCompiler.compileNodePred(json("hasClassNameEndsWith" to "TextView"))
        assertTrue(pred(node(className = "android.widget.TextView")))
        assertFalse(pred(node(className = "android.widget.Button")))
    }

    // =========================================================================
    // compileNodePred — boolean flag predicates
    // =========================================================================

    @Test
    fun `isClickable passes for clickable nodes`() {
        val pred = RuleCompiler.compileNodePred(json("isClickable" to true))
        assertTrue(pred(node(isClickable = true)))
        assertFalse(pred(node(isClickable = false)))
    }

    @Test
    fun `isEnabled passes for enabled nodes`() {
        val pred = RuleCompiler.compileNodePred(json("isEnabled" to true))
        assertTrue(pred(node(isEnabled = true)))
        assertFalse(pred(node(isEnabled = false)))
    }

    @Test
    fun `isChecked passes for checked nodes`() {
        val pred = RuleCompiler.compileNodePred(json("isChecked" to true))
        assertTrue(pred(node(isChecked = 1)))
        assertFalse(pred(node(isChecked = 0)))
    }

    @Test
    fun `hasChildren passes for nodes with children`() {
        val pred = RuleCompiler.compileNodePred(json("hasChildren" to true))
        val withChild = UiNode(children = mutableListOf(UiNode(text = "child")))
        assertTrue(pred(withChild))
        assertFalse(pred(node()))
    }

    @Test
    fun `isLeaf passes for nodes without children`() {
        val pred = RuleCompiler.compileNodePred(json("isLeaf" to true))
        assertTrue(pred(node()))
        val withChild = UiNode(children = mutableListOf(UiNode(text = "child")))
        assertFalse(pred(withChild))
    }

    // =========================================================================
    // compileNodePred — logical combinators
    // =========================================================================

    @Test
    fun `all requires every predicate to pass`() {
        val pred = RuleCompiler.compileNodePred(
            parseJson("""{"all": [{"hasText": "Accept"}, {"isClickable": true}]}""")
        )
        assertTrue(pred(node(text = "Accept", isClickable = true)))
        assertFalse(pred(node(text = "Accept", isClickable = false)))
        assertFalse(pred(node(text = "Other", isClickable = true)))
    }

    @Test
    fun `any passes when at least one predicate passes`() {
        val pred = RuleCompiler.compileNodePred(
            parseJson("""{"any": [{"hasText": "Accept"}, {"hasText": "Decline"}]}""")
        )
        assertTrue(pred(node(text = "Accept")))
        assertTrue(pred(node(text = "Decline")))
        assertFalse(pred(node(text = "Other")))
    }

    @Test
    fun `not negates the inner predicate`() {
        val pred = RuleCompiler.compileNodePred(parseJson("""{"not": {"hasText": "Accept"}}"""))
        assertFalse(pred(node(text = "Accept")))
        assertTrue(pred(node(text = "Decline")))
        assertTrue(pred(node(text = null)))
    }

    // =========================================================================
    // compileTreePred
    // =========================================================================

    @Test
    fun `allTextContains passes when joined tree text contains substring`() {
        val pred = RuleCompiler.compileTreePred(json("allTextContains" to "accept"))
        val t = tree(node(text = "Accept"), text = "Other")
        assertTrue(pred(t))
    }

    @Test
    fun `allTextContains fails when substring not in tree`() {
        val pred = RuleCompiler.compileTreePred(json("allTextContains" to "missing"))
        assertFalse(pred(tree(node(text = "Accept"))))
    }

    @Test
    fun `allTextContainsAll requires all strings in tree text`() {
        val pred = RuleCompiler.compileTreePred(
            parseJson("""{"allTextContainsAll": ["accept", "decline"]}""")
        )
        val t = tree(node(text = "Accept"), node(text = "Decline"))
        assertTrue(pred(t))
        assertFalse(pred(tree(node(text = "Accept"))))
    }

    @Test
    fun `allTextContainsAny requires at least one string in tree text`() {
        val pred = RuleCompiler.compileTreePred(
            parseJson("""{"allTextContainsAny": ["accept", "confirm"]}""")
        )
        assertTrue(pred(tree(node(text = "Accept"))))
        assertTrue(pred(tree(node(text = "Confirm pickup"))))
        assertFalse(pred(tree(node(text = "Other"))))
    }

    @Test
    fun `exists passes when matching node found in tree`() {
        val pred = RuleCompiler.compileTreePred(parseJson("""{"exists": {"hasText": "Accept"}}"""))
        val t = tree(node(text = "Accept"), node(text = "Other"))
        assertTrue(pred(t))
    }

    @Test
    fun `exists fails when no matching node in tree`() {
        val pred = RuleCompiler.compileTreePred(parseJson("""{"exists": {"hasText": "Accept"}}"""))
        assertFalse(pred(tree(node(text = "Decline"))))
    }

    @Test
    fun `notExists passes when no matching node`() {
        val pred = RuleCompiler.compileTreePred(parseJson("""{"notExists": {"hasText": "Accept"}}"""))
        assertTrue(pred(tree(node(text = "Decline"))))
        assertFalse(pred(tree(node(text = "Accept"))))
    }

    @Test
    fun `tree all combinator`() {
        val pred = RuleCompiler.compileTreePred(
            parseJson("""{"all": [{"allTextContains": "foo"}, {"allTextContains": "bar"}]}""")
        )
        assertTrue(pred(tree(node(text = "foo"), node(text = "bar"))))
        assertFalse(pred(tree(node(text = "foo"))))
    }

    @Test
    fun `tree not combinator`() {
        val pred = RuleCompiler.compileTreePred(
            parseJson("""{"not": {"allTextContains": "sensitive"}}""")
        )
        assertTrue(pred(tree(node(text = "Normal screen"))))
        assertFalse(pred(tree(node(text = "sensitive content"))))
    }

    // =========================================================================
    // compileNotifPred
    // =========================================================================

    @Test
    fun `titleContains matches notification title case-insensitively`() {
        val pred = RuleCompiler.compileNotifPred(json("titleContains" to "New Order"))
        assertTrue(pred(raw(title = "New Order")))
        assertTrue(pred(raw(title = "NEW ORDER AVAILABLE")))
        assertFalse(pred(raw(title = "DoorDash")))
        assertFalse(pred(raw(title = null)))
    }

    @Test
    fun `textContains matches notification text`() {
        val pred = RuleCompiler.compileNotifPred(json("textContains" to "expired"))
        assertTrue(pred(raw(text = "Your scheduled dash has expired")))
        assertFalse(pred(raw(text = "Your dash is active")))
    }

    @Test
    fun `anyFieldMatchesRegex matches against full text`() {
        val pred = RuleCompiler.compileNotifPred(
            parseJson("""{"anyFieldMatchesRegex": "added \\$\\d+\\.\\d{2} tip"}""")
        )
        assertTrue(pred(raw(bigText = "added \$5.00 tip on a past H-E-B order delivered at 4/26, 3:15 PM")))
        assertFalse(pred(raw(text = "You received a tip")))
    }

    @Test
    fun `anyFieldContainsAll requires all substrings present across all fields`() {
        val pred = RuleCompiler.compileNotifPred(
            parseJson("""{"anyFieldContainsAll": ["scheduled", "expired"]}""")
        )
        assertTrue(pred(raw(text = "Your scheduled dash has expired")))
        assertFalse(pred(raw(text = "Your scheduled dash starts soon")))
        assertFalse(pred(raw(text = "Your promo has expired")))
    }

    @Test
    fun `anyFieldContainsAny passes when any substring matches`() {
        val pred = RuleCompiler.compileNotifPred(
            parseJson("""{"anyFieldContainsAny": ["new order", "order available"]}""")
        )
        assertTrue(pred(raw(title = "New Order")))
        assertTrue(pred(raw(text = "An order available for pickup")))
        assertFalse(pred(raw(title = "DoorDash", text = "Something else")))
    }

    @Test
    fun `isClearable matches clearable notifications`() {
        val pred = RuleCompiler.compileNotifPred(json("isClearable" to true))
        val clearable = RawNotificationData(
            title = null, text = null, bigText = null, tickerText = null,
            packageName = "com.doordash.driverapp", postTime = 0L, isClearable = true,
        )
        val notClearable = clearable.copy(isClearable = false)
        assertTrue(pred(clearable))
        assertFalse(pred(notClearable))
    }

    @Test
    fun `notif not combinator negates predicate`() {
        val pred = RuleCompiler.compileNotifPred(
            parseJson("""{"not": {"titleContains": "New Order"}}""")
        )
        assertFalse(pred(raw(title = "New Order")))
        assertTrue(pred(raw(title = "DoorDash")))
    }

    @Test
    fun `notif all combinator`() {
        val pred = RuleCompiler.compileNotifPred(
            parseJson("""{"all": [{"titleContains": "New"}, {"textContains": "order"}]}""")
        )
        assertTrue(pred(raw(title = "New Order", text = "An order is available")))
        assertFalse(pred(raw(title = "New Order", text = "Something else")))
        assertFalse(pred(raw(title = "DoorDash", text = "An order is available")))
    }

    // =========================================================================
    // Security caps
    // =========================================================================

    @Test(expected = RuleCompileException::class)
    fun `regex length exceeding MAX_REGEX_LENGTH throws`() {
        val pattern = "a".repeat(RuleCompiler.MAX_REGEX_LENGTH + 1)
        RuleCompiler.compileNodePred(parseJson("""{"hasTextMatchesRegex": "$pattern"}"""))
    }

    @Test(expected = RuleCompileException::class)
    fun `invalid regex throws RuleCompileException`() {
        RuleCompiler.compileNodePred(parseJson("""{"hasTextMatchesRegex": "[invalid("}"""))
    }

    @Test(expected = RuleCompileException::class)
    fun `unknown node predicate key throws`() {
        RuleCompiler.compileNodePred(parseJson("""{"unknownKey": "value"}"""))
    }

    @Test(expected = RuleCompileException::class)
    fun `unknown tree predicate key throws`() {
        RuleCompiler.compileTreePred(parseJson("""{"unknownKey": "value"}"""))
    }

    @Test(expected = RuleCompileException::class)
    fun `unknown notif predicate key throws`() {
        RuleCompiler.compileNotifPred(parseJson("""{"unknownKey": "value"}"""))
    }

    @Test(expected = RuleCompileException::class)
    fun `rule exceeding MAX_BRANCHES_PER_RULE throws (#419)`() {
        val branches = (0..RuleCompiler.MAX_BRANCHES_PER_RULE).joinToString(",") {
            """{ "require": { "exists": { "hasText": "x$it" } } }"""
        }
        val rule = """[{ "id": "dd.screen.fat", "priority": 7000, "branches": [ $branches ] }]"""
        RuleCompiler.compileRules<UiNode>(parseJson(rule).jsonArray, RuleContext.SCREEN)
    }

    @Test
    fun `rule at MAX_BRANCHES_PER_RULE compiles (#419 boundary)`() {
        val branches = (0 until RuleCompiler.MAX_BRANCHES_PER_RULE).joinToString(",") {
            """{ "require": { "exists": { "hasText": "x$it" } } }"""
        }
        val rule = """[{ "id": "dd.screen.atcap", "priority": 7001, "branches": [ $branches ] }]"""
        val compiled = RuleCompiler.compileRules<UiNode>(parseJson(rule).jsonArray, RuleContext.SCREEN)
        assertEquals(RuleCompiler.MAX_BRANCHES_PER_RULE, compiled.single().branches.size)
    }

    @Test(expected = RuleCompileException::class)
    fun `rule exceeding MAX_EFFECTS_PER_RULE throws (#419)`() {
        val effects = (0..RuleCompiler.MAX_EFFECTS_PER_RULE).joinToString(",") {
            """{ "log": { "type": "T$it" } }"""
        }
        val rule = """[{
            "id": "dd.screen.effecty", "priority": 7002,
            "require": { "exists": { "hasText": "x" } },
            "effects": [ $effects ]
        }]"""
        RuleCompiler.compileRules<UiNode>(parseJson(rule).jsonArray, RuleContext.SCREEN)
    }

    @Test
    fun `rule at MAX_EFFECTS_PER_RULE compiles (#419 boundary)`() {
        val effects = (0 until RuleCompiler.MAX_EFFECTS_PER_RULE).joinToString(",") {
            """{ "log": { "type": "T$it" } }"""
        }
        val rule = """[{
            "id": "dd.screen.effectcap", "priority": 7003,
            "require": { "exists": { "hasText": "x" } },
            "effects": [ $effects ]
        }]"""
        val compiled = RuleCompiler.compileRules<UiNode>(parseJson(rule).jsonArray, RuleContext.SCREEN)
        assertEquals(1, compiled.size)
    }

    @Test(expected = RuleCompileException::class)
    fun `node pred depth limit throws`() {
        var json = """{"hasText": "x"}"""
        repeat(RuleCompiler.MAX_DEPTH + 2) { json = """{"not": $json}""" }
        RuleCompiler.compileNodePred(Json.parseToJsonElement(json))
    }

    @Test(expected = RuleCompileException::class)
    fun `tree pred depth limit throws`() {
        var json = """{"allTextContains": "x"}"""
        repeat(RuleCompiler.MAX_DEPTH + 2) { json = """{"not": $json}""" }
        RuleCompiler.compileTreePred(Json.parseToJsonElement(json))
    }

    @Test(expected = RuleCompileException::class)
    fun `coalesce with a top-level transform throws - it would be silently dropped (#549)`() {
        // A coalesce returns the chosen branch verbatim; a top-level transform is NOT applied. For a
        // PII field (sha256 at the top instead of in each branch) that would leak the raw value, so
        // the compiler must reject it — the transform has to live inside each branch.
        val rule = """
            [{
              "id": "test.coalesce.toptransform",
              "priority": 9999,
              "state": { "flow": "task:dropoff:navigation" },
              "require": { "exists": { "hasText": "x" } },
              "parse": {
                "as": "task",
                "fields": {
                  "phase": "DROPOFF",
                  "customerAddressHash": {
                    "coalesce": [ { "find": { "hasIdSuffix": "address_line_1" }, "read": "text" } ],
                    "transform": "sha256"
                  }
                }
              }
            }]
        """.trimIndent()
        RuleCompiler.compileRules<UiNode>(parseJson(rule).jsonArray, RuleContext.SCREEN)
    }

    // =========================================================================
    // compileEffectEntry — verb validation
    // =========================================================================

    private val compiler = RuleCompiler

    @Test(expected = RuleCompileException::class)
    fun `compileEffectEntry rejects rule-declared click - actuation is app-owned`() {
        // #425: rules expose target bindings; they can never declare a tap.
        compiler.compileEffectEntry(
            parseJson("""{"click": "${'$'}acceptBtn"}""").jsonObject
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `compileEffectEntry rejects future gesture wires too`() {
        compiler.compileEffectEntry(
            parseJson("""{"swipe": {"direction": "up"}}""").jsonObject
        )
    }

    @Test
    fun `compileEffectEntry accepts screenshot verb`() {
        val effect = compiler.compileEffectEntry(
            parseJson("""{"screenshot": {"prefix": "Offer"}}""").jsonObject
        )
        assertEquals(cloud.trotter.log.gig.domain.pipeline.EffectVerb.SCREENSHOT, effect.verb)
        assertEquals("Offer", effect.args["prefix"])
    }

    @Test
    fun `compileEffectEntry accepts bubble verb with args`() {
        val effect = compiler.compileEffectEntry(
            parseJson("""{"bubble": {"text": "Hello", "persona": "dispatcher"}}""").jsonObject
        )
        assertEquals(cloud.trotter.log.gig.domain.pipeline.EffectVerb.BUBBLE, effect.verb)
        assertEquals("Hello", effect.args["text"])
        assertEquals("dispatcher", effect.args["persona"])
    }

    @Test
    fun `compileEffectEntry accepts verb with no args`() {
        val effect = compiler.compileEffectEntry(
            parseJson("""{"evaluate_offer": {}}""").jsonObject
        )
        assertEquals(cloud.trotter.log.gig.domain.pipeline.EffectVerb.EVALUATE_OFFER, effect.verb)
        assertTrue(effect.args.isEmpty())
    }

    @Test(expected = RuleCompileException::class)
    fun `compileEffectEntry rejects unknown verb`() {
        compiler.compileEffectEntry(
            parseJson("""{"explode": {}}""").jsonObject
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `compileEffectEntry rejects missing verb`() {
        compiler.compileEffectEntry(
            parseJson("""{"onlyIf": {"fieldEquals": {"field": "x", "value": "y"}}}""").jsonObject
        )
    }

    // =========================================================================
    // compileEffectEntry — format enforcement
    // =========================================================================

    @Test(expected = RuleCompileException::class)
    fun `compileEffectEntry rejects multiple verb keys`() {
        compiler.compileEffectEntry(
            parseJson("""{"screenshot": {}, "bubble": {"text": "hi"}}""").jsonObject
        )
    }

    // =========================================================================
    // compileEffectEntry — arg key validation
    // =========================================================================

    @Test(expected = RuleCompileException::class)
    fun `compileEffectEntry rejects unknown arg key for screenshot`() {
        compiler.compileEffectEntry(
            parseJson("""{"screenshot": {"badKey": "value"}}""").jsonObject
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `compileEffectEntry rejects unknown arg key for bubble`() {
        compiler.compileEffectEntry(
            parseJson("""{"bubble": {"text": "ok", "unknown": "bad"}}""").jsonObject
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `compileEffectEntry rejects args on verb with no allowed args`() {
        compiler.compileEffectEntry(
            parseJson("""{"evaluate_offer": {"surprise": "bad"}}""").jsonObject
        )
    }

    @Test
    fun `compileEffectEntry preserves onlyIf gate`() {
        val effect = compiler.compileEffectEntry(
            parseJson("""{"screenshot": {"prefix": "Offer"}, "onlyIf": {"fieldEquals": {"field": "intent", "value": "accept"}}}""").jsonObject
        )
        assertTrue(effect.onlyIf is cloud.trotter.log.gig.domain.pipeline.ParsedFieldsGate.FieldEquals)
    }

    @Test
    fun `compileEffectEntry preserves dedupeKey and throttleMs`() {
        val effect = compiler.compileEffectEntry(
            parseJson("""{"screenshot": {"prefix": "Offer"}, "dedupeKey": "offer-ss", "throttleMs": 1000}""").jsonObject
        )
        assertEquals("offer-ss", effect.dedupeKey)
        assertEquals(1000L, effect.throttleMs)
    }

    // =========================================================================
    // compileTransitionOverrides — trigger validation
    // =========================================================================

    @Test
    fun `compileTransitionOverrides accepts known trigger keys`() {
        val overrides = compiler.compileTransitionOverrides(
            parseJson("""{
                "mode:online": [{"session_start": {"platformName": "Uber"}}],
                "mode:offline": [{"session_end": {}}, {"odometer_stop": {}}]
            }""").jsonObject
        )
        assertEquals(2, overrides.size)
        assertTrue(overrides.containsKey("mode:online"))
        assertTrue(overrides.containsKey("mode:offline"))
        assertEquals(1, overrides["mode:online"]!!.size)
        assertEquals(2, overrides["mode:offline"]!!.size)
    }

    @Test(expected = RuleCompileException::class)
    fun `compileTransitionOverrides rejects unknown trigger key`() {
        compiler.compileTransitionOverrides(
            parseJson("""{"mode:turbo": [{"log": {}}]}""").jsonObject
        )
    }

    @Test
    fun `compileTransitionOverrides validates effect verbs within overrides`() {
        // Should compile successfully — effects inside overrides go through compileEffectEntry
        val overrides = compiler.compileTransitionOverrides(
            parseJson("""{
                "task:start": [
                    {"odometer_resume": {}},
                    {"log": {"type": "TASK_START"}},
                    {"bubble": {"text": "Task started"}}
                ]
            }""").jsonObject
        )
        assertEquals(3, overrides["task:start"]!!.size)
        assertEquals(
            cloud.trotter.log.gig.domain.pipeline.EffectVerb.ODOMETER_RESUME,
            overrides["task:start"]!![0].verb,
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `compileTransitionOverrides rejects unknown verb inside override`() {
        compiler.compileTransitionOverrides(
            parseJson("""{"mode:online": [{"teleport": {}}]}""").jsonObject
        )
    }

    @Test
    fun `compileTransitionOverrides returns empty map for empty input`() {
        val overrides = compiler.compileTransitionOverrides(
            parseJson("""{}""").jsonObject
        )
        assertTrue(overrides.isEmpty())
    }

    // =========================================================================
    // Shape contract validation (M3)
    // =========================================================================

    @Test(expected = RuleCompileException::class)
    fun `offer without payAmount throws RuleCompileException`() {
        ParsedFieldsFactory.validateShapeFields(
            "offer", setOf("distance", "timeToCompleteMinutes"), "test.rule",
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `offer without distance throws RuleCompileException`() {
        ParsedFieldsFactory.validateShapeFields(
            "offer", setOf("payAmount", "timeToCompleteMinutes"), "test.rule",
        )
    }

    // Rules contract 2 (#1712): the platform's time is optional. The evaluator estimates minutes
    // from distance and handling, so a card that shows no time (Instacart's batch) is a whole offer.
    @Test
    fun `offer without a time field passes validation`() {
        ParsedFieldsFactory.validateShapeFields(
            "offer", setOf("payAmount", "distance"), "test.rule",
        )
    }

    @Test
    fun `a timeless offer rule compiles and one missing pay or distance is rejected`() {
        val pay = """"payAmount":{"literal":12.05}"""
        val miles = """"distance":{"literal":3.4}"""
        for ((fields, expected) in listOf("$pay,$miles" to 1, pay to 0, miles to 0)) {
            val parse = """"parse":{"as":"offer","fields":{$fields}}"""
            for (body in listOf("$parse,\"branches\":[{}]", "\"branches\":[{$parse}]")) {
                val rules = RuleCompiler.compileRules<UiNode>(
                    parseJson("""[{"id":"test.screen.offer","priority":10,$body}]""").jsonArray,
                    RuleContext.SCREEN,
                )
                assertEquals(fields, expected, rules.size)
            }
        }
    }

    @Test
    fun `offer with deliveryTimeText passes validation`() {
        ParsedFieldsFactory.validateShapeFields(
            "offer", setOf("payAmount", "distance", "deliveryTimeText"), "test.rule",
        )
    }

    @Test
    fun `offer with timeToCompleteMinutes passes validation`() {
        ParsedFieldsFactory.validateShapeFields(
            "offer", setOf("payAmount", "distance", "timeToCompleteMinutes"), "test.rule",
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `post_task without totalPay throws RuleCompileException`() {
        ParsedFieldsFactory.validateShapeFields(
            "post_task", setOf("appPay", "customerTips"), "test.rule",
        )
    }

    @Test
    fun `post_task with totalPay passes validation`() {
        ParsedFieldsFactory.validateShapeFields(
            "post_task", setOf("totalPay"), "test.rule",
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `session_ended without totalEarnings throws RuleCompileException`() {
        ParsedFieldsFactory.validateShapeFields(
            "session_ended", setOf("sessionDurationMillis"), "test.rule",
        )
    }

    @Test
    fun `session_ended with totalEarnings passes validation`() {
        ParsedFieldsFactory.validateShapeFields(
            "session_ended", setOf("totalEarnings"), "test.rule",
        )
    }

    @Test
    fun `shape with no required fields passes validation`() {
        ParsedFieldsFactory.validateShapeFields("idle", setOf("anything"), "test.rule")
        ParsedFieldsFactory.validateShapeFields("task", emptySet(), "test.rule")
        ParsedFieldsFactory.validateShapeFields("noise", emptySet(), "test.rule")
    }

    @Test
    fun `unknown shape passes validation`() {
        ParsedFieldsFactory.validateShapeFields("future_shape", emptySet(), "test.rule")
    }

    @Test
    fun `offer shape rule missing payAmount is caught at compile and isolates the rule (item 4 skip)`() {
        // The shape-contract violation is an authoring malformation, not a
        // fail-closed security control, so #293 item 4 isolates it to a per-rule
        // SKIP (WARN'd) rather than failing the whole file — the missing required
        // field is still caught at compile (the rule never becomes a live offer
        // matcher; a bad offer never recognizes → surface UNKNOWN → safe).
        val ruleJson = """[{
            "id": "test.screen.bad_offer",
            "priority": 10,
            "require": { "exists": { "hasText": "Accept" } },
            "parse": {
                "as": "offer",
                "fields": {
                    "distance": { "find": { "hasText": "5 mi" }, "read": "text" }
                }
            }
        }]"""
        val compiled = RuleCompiler.compileRules<UiNode>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.SCREEN,
        )
        assertTrue("the malformed offer rule must be skipped, not compiled", compiled.isEmpty())
    }

    @Test
    fun `compileRules accepts offer shape rule with required fields`() {
        val ruleJson = """[{
            "id": "test.screen.good_offer",
            "priority": 10,
            "require": { "exists": { "hasText": "Accept" } },
            "parse": {
                "as": "offer",
                "fields": {
                    "payAmount": { "find": { "hasTextMatchesRegex": "\\$\\d" }, "read": "text" },
                    "distance": { "find": { "hasTextMatchesRegex": "\\d.*mi" }, "read": "text" },
                    "deliveryTimeText": { "find": { "hasTextMatchesRegex": "\\d+:\\d+" }, "read": "text" }
                }
            }
        }]"""
        val rules = RuleCompiler.compileRules<UiNode>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.SCREEN,
        )
        assertEquals(1, rules.size)
    }

    // =========================================================================
    // redact block + sha256⇒redact enforcement (#598)
    // =========================================================================

    @Test(expected = RuleCompileException::class)
    fun `screen rule with sha256 transform but no redact block fails compile`() {
        val ruleJson = """[{
            "id": "doordash.screen.leaky",
            "priority": 10,
            "require": { "exists": { "hasTextStartsWith": "Deliver to" } },
            "parse": {
                "as": "task",
                "fields": {
                    "customerNameHash": {
                        "find": { "hasTextStartsWith": "Deliver to" },
                        "read": "text",
                        "transform": [ { "stripPrefixes": ["Deliver to "] }, "sha256" ]
                    }
                }
            }
        }]"""
        RuleCompiler.compileRules<UiNode>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.SCREEN,
        )
    }

    @Test
    fun `screen rule with sha256 and a redact block compiles and carries the redact`() {
        val ruleJson = """[{
            "id": "doordash.screen.safe",
            "priority": 10,
            "require": { "exists": { "hasTextStartsWith": "Deliver to" } },
            "redact": [
                { "find": { "hasTextStartsWith": "Deliver to" }, "keepPrefix": ["Deliver to "], "normalize": "customerName" }
            ],
            "parse": {
                "as": "task",
                "fields": {
                    "customerNameHash": {
                        "find": { "hasTextStartsWith": "Deliver to" },
                        "read": "text",
                        "transform": [ { "stripPrefixes": ["Deliver to "] }, "normalizeCustomerName", "sha256" ]
                    }
                }
            }
        }]"""
        val rules = RuleCompiler.compileRules<UiNode>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.SCREEN,
        )
        assertEquals(1, rules.size)
        assertFalse(rules[0].redact.isEmpty())
    }

    @Test
    fun `redact masks matched node text keeping the declared prefix`() {
        val ruleJson = """[{
            "id": "doordash.screen.dropoff",
            "priority": 10,
            "require": { "exists": { "hasTextStartsWith": "Deliver to" } },
            "redact": [
                { "find": { "hasTextStartsWith": "Deliver to" }, "keepPrefix": ["Deliver to "] },
                { "find": { "hasIdSuffix": "address_line_1" } }
            ]
        }]"""
        val rule = RuleCompiler.compileRules<UiNode>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.SCREEN,
        )[0]
        val tree = UiNode(
            children = listOf(
                UiNode(text = "Deliver to Jane Q. Doe"),
                UiNode(viewIdResourceName = "com.x:id/address_line_1", text = "123 Secret St"),
                UiNode(text = "Directions"),
            ),
        )
        val redacted = rule.redact.apply(tree)
        // #623: masked portion carries a `[redacted:<4hex>]` distinctness suffix.
        assertTrue(
            "marker kept, name masked with distinctness suffix",
            Regex("""^Deliver to \[redacted:[0-9a-f]{4}\]$""").matches(redacted.children[0].text!!),
        )
        assertTrue(
            "address masked whole with distinctness suffix",
            Regex("""^\[redacted:[0-9a-f]{4}\]$""").matches(redacted.children[1].text!!),
        )
        assertEquals("Directions", redacted.children[2].text)
        // Original tree is untouched.
        assertEquals("Deliver to Jane Q. Doe", tree.children[0].text)
    }

    @Test
    fun `notification rule with sha256 does not require a redact block`() {
        // The sha256->redact compile gate is SCREEN-scoped. Notification-envelope
        // redaction is opt-in `redact` vocabulary (#620), not compiler-enforced.
        val ruleJson = """[{
            "id": "doordash.notification.customer_message",
            "priority": 10,
            "require": { "channelIdContains": "message" },
            "parse": {
                "fields": {
                    "senderHash": { "from": "title", "transform": "sha256" }
                }
            }
        }]"""
        val rules = RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        )
        assertEquals(1, rules.size)
    }

    // =========================================================================
    // notification redact block (#620)
    // =========================================================================

    @Test
    fun `notification redact compiles both whole-field and regex-capture maskers`() {
        val ruleJson = """[{
            "id": "doordash.notification.customer_message",
            "priority": 10,
            "require": { "channelIdContains": "chat" },
            "redact": {
                "title": { "keepPrefix": [ "Message from " ] },
                "text": {},
                "bigText": { "match": "^(.+?)'s order is ready for pickup at ", "maskGroup": 1 }
            }
        }]"""
        val rule = RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        ).single()
        assertFalse("notif redact must compile onto the rule", rule.notifRedact.isEmpty())

        val masked = rule.notifRedact.apply(
            raw(title = "Message from Jennifer", text = "gate code is 4412", bigText = "Adam's order is ready for pickup at 7-Eleven"),
        )
        // Whole-field with keepPrefix: marker kept, name masked.
        assertTrue(Regex("""^Message from \[redacted:[0-9a-f]{4}\]$""").matches(masked.title!!))
        // Whole-field: body fully masked.
        assertTrue(Regex("""^\[redacted:[0-9a-f]{4}\]$""").matches(masked.text!!))
        // Regex-capture: name masked, store kept.
        assertFalse("customer name gone", masked.bigText!!.contains("Adam"))
        assertTrue("store kept", masked.bigText!!.contains("7-Eleven"))
        assertTrue(
            Regex("""^\[redacted:[0-9a-f]{4}\]'s order is ready for pickup at 7-Eleven$""")
                .matches(masked.bigText!!),
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `notification redact rejects an unknown field`() {
        val ruleJson = """[{
            "id": "doordash.notification.bad_field",
            "priority": 11,
            "require": { "channelIdContains": "chat" },
            "redact": { "notAField": {} }
        }]"""
        RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        )
    }

    @Test
    fun `notification regex-capture mask fails CLOSED when the pattern does not match (F2b)`() {
        // The require gate admitted the notification but the capture regex drifted
        // and does not match — masking the group would ship the RAW field. It must
        // mask the WHOLE field instead.
        val ruleJson = """[{
            "id": "doordash.notification.order_ready",
            "priority": 10,
            "require": { "anyFieldContains": "ready" },
            "redact": { "text": { "match": "^(.+?)'s order is ready for pickup at ", "maskGroup": 1 } }
        }]"""
        val rule = RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        ).single()
        val masked = rule.notifRedact.apply(raw(text = "Your order is ready!"))
        assertEquals("whole field masked when the capture regex misses", "[redacted]", masked.text)
    }

    @Test
    fun `notification plainMask drops the 4hex suffix, keeps the prefix (#987)`() {
        // #987: the masked remainder of the deposit push is a FIXED clause whose only variable is
        // the dasher's own banking amount, so the distinctness suffix would be an inversion
        // oracle. `plainMask` is the flat-string twin of the screen redact's #795 flag.
        val ruleJson = """[{
            "id": "doordash.notification.earnings_deposit",
            "priority": 26,
            "require": { "anyFieldContains": "have been deposited" },
            "redact": { "text": { "keepPrefix": ["Your Dasher earnings for "], "plainMask": true } }
        }]"""
        val rule = RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        ).single()
        val masked = rule.notifRedact.apply(
            raw(text = "Your Dasher earnings for \$41.07 have been deposited to your DoorDash Crimson account."),
        )
        assertEquals("Your Dasher earnings for [redacted]", masked.text)
    }

    @Test(expected = RuleCompileException::class)
    fun `notification redact rejects plainMask beside a capture match (#987)`() {
        // `plainMask` shapes the WHOLE-field mask; on the regex-capture form it would be a
        // silently ignored flag. Fail loud, the #795 posture.
        val ruleJson = """[{
            "id": "doordash.notification.bad_plain",
            "priority": 12,
            "require": { "channelIdContains": "chat" },
            "redact": { "text": { "match": "(foo)", "maskGroup": 1, "plainMask": true } }
        }]"""
        RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `notification redact rejects an out-of-range maskGroup (F3)`() {
        // Pattern has 2 capturing groups; maskGroup 5 would throw
        // IndexOutOfBoundsException at capture — reject at COMPILE (fail closed).
        val ruleJson = """[{
            "id": "doordash.notification.bad_group",
            "priority": 12,
            "require": { "channelIdContains": "chat" },
            "redact": { "text": { "match": "(foo)(bar)", "maskGroup": 5 } }
        }]"""
        RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `a redact on a CLICK rule is rejected (F5)`() {
        // redact compiles only for SCREEN, notifRedact only for NOTIFICATION — a
        // CLICK-context redact silently vanishes, so reject it at compile.
        val ruleJson = """[{
            "id": "doordash.click.some_button",
            "priority": 99,
            "screenIs": "offer_popup",
            "require": { "hasText": "Accept" },
            "redact": [ { "find": { "hasTextStartsWith": "Deliver to " } } ]
        }]"""
        RuleCompiler.compileRules<UiNode>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.CLICK,
        )
    }

    // =========================================================================
    // screenIs (#1104)
    // =========================================================================

    private fun clickRule(screenIs: String): CompiledRule<UiNode> {
        val ruleJson = """[{
            "id": "doordash.click.decline_offer",
            "priority": 20,
            "screenIs": $screenIs,
            "intent": "decline_offer",
            "require": { "hasAnyText": "Decline offer" }
        }]"""
        return RuleCompiler.compileRules<UiNode>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.CLICK,
        ).single()
    }

    @Test
    fun `screenIs compiles a single string into a one-element set (#1104)`() {
        assertEquals(
            setOf("offer_popup_confirm_decline"),
            clickRule("\"offer_popup_confirm_decline\"").branches.single().screenIs,
        )
    }

    @Test
    fun `screenIs compiles an array into the set of accepted targets (#1104)`() {
        // The fielded #1104 declaration: the confirm tap can be classified while the platform's
        // cached target is still the offer card, so the rule names both.
        assertEquals(
            setOf("offer_popup_confirm_decline", "offer_popup"),
            clickRule("""["offer_popup_confirm_decline", "offer_popup"]""").branches.single().screenIs,
        )
    }

    @Test
    fun `an absent screenIs leaves the branch unconstrained (#1104)`() {
        val ruleJson = """[{
            "id": "doordash.click.take_photo",
            "priority": 35,
            "intent": "take_photo",
            "require": { "hasIdSuffix": "capture_button" }
        }]"""
        val rule = RuleCompiler.compileRules<UiNode>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.CLICK,
        ).single()
        assertNull("no screenIs ⇒ null ⇒ unconstrained", rule.branches.single().screenIs)
    }

    @Test(expected = RuleCompileException::class)
    fun `an EMPTY screenIs array is rejected (#1104)`() {
        // A constraint that matches no screen would silently disable the rule — reject the file
        // rather than compile a branch that can never fire.
        clickRule("[]")
    }

    @Test(expected = RuleCompileException::class)
    fun `a non-string screenIs member is rejected (#1104)`() {
        clickRule("""["offer_popup", 7]""")
    }

    @Test(expected = RuleCompileException::class)
    fun `a non-string non-array screenIs is rejected (#1104)`() {
        // Untrusted rule JSON (#192): a malformed constraint must never degrade to
        // "unconstrained", which would turn a screen-scoped actuation target into a global one.
        clickRule("7")
    }

    // =========================================================================
    // enumeratePermissions
    // =========================================================================

    @Test
    fun `enumeratePermissions returns tiers from effects and overrides`() {
        val rule = CompiledRule<UiNode>(
            id = "test.rule", priority = 10, overrideable = true,
            branches = listOf(
                CompiledBranch(
                    intent = "OFFER",
                    predicate = { true },
                    effects = listOf(
                        CompiledEffect(verb = cloud.trotter.log.gig.domain.pipeline.EffectVerb.SCREENSHOT),
                        CompiledEffect(verb = cloud.trotter.log.gig.domain.pipeline.EffectVerb.LOG),
                    ),
                    transitionOverrides = mapOf(
                        "mode:online" to listOf(
                            CompiledEffect(verb = cloud.trotter.log.gig.domain.pipeline.EffectVerb.ODOMETER_START),
                        ),
                    ),
                ),
            ),
        )
        val tiers = compiler.enumeratePermissions(listOf(rule))
        // SCREENSHOT → ACCESSIBILITY, LOG → NONE (excluded), ODOMETER_START → LOCATION
        assertTrue(tiers.contains(cloud.trotter.log.gig.domain.pipeline.PermissionTier.ACCESSIBILITY))
        assertTrue(tiers.contains(cloud.trotter.log.gig.domain.pipeline.PermissionTier.LOCATION))
        assertFalse("NONE should be excluded", tiers.contains(cloud.trotter.log.gig.domain.pipeline.PermissionTier.NONE))
    }

    @Test
    fun `enumeratePermissions returns empty for rules with no effects`() {
        val rule = CompiledRule<UiNode>(
            id = "test.rule", priority = 10, overrideable = true,
            branches = listOf(
                CompiledBranch(intent = "IDLE", predicate = { true }),
            ),
        )
        assertTrue(compiler.enumeratePermissions(listOf(rule)).isEmpty())
    }

    // =========================================================================
    // effect meta keys
    // =========================================================================

    @Test
    fun `compileEffectEntry treats meta keys as meta - not as a second verb`() {
        // Regression guard: meta keys alongside a verb must not be flagged
        // as multiple verb keys.
        val obj = parseJson("""{"log": {"type": "X"}, "throttleMs": 1000, "dedupeKey": "k"}""").jsonObject
        val effect = RuleCompiler.compileEffectEntry(obj)
        assertEquals(1000L, effect.throttleMs)
        assertEquals("k", effect.dedupeKey)
    }

    // =========================================================================
    // reject inheritance (#1222)
    // =========================================================================

    @Test
    fun `a rule-level reject applies to every branch alongside its own rejects (#1222)`() {
        val rule = """
            [{
              "id": "test.screen.branched_reject",
              "priority": 9001,
              "reject": [ { "exists": { "hasText": "blocked" } } ],
              "branches": [
                {
                  "intent": "first",
                  "require": { "exists": { "hasText": "first" } },
                  "reject": [ { "exists": { "hasText": "first blocked" } } ]
                },
                {
                  "intent": "second",
                  "require": { "exists": { "hasText": "second" } }
                }
              ]
            }]
        """.trimIndent()
        val ruleset = Ruleset(RuleCompiler.compileRules<UiNode>(parseJson(rule).jsonArray, RuleContext.SCREEN))

        for (intent in listOf("first", "second")) {
            assertNull(ruleset.matchFirst(tree(node(text = intent), node(text = "blocked"))))
            assertEquals(intent, ruleset.matchFirst(tree(node(text = intent)))?.intent)
        }
        assertNull(ruleset.matchFirst(tree(node(text = "first"), node(text = "first blocked"))))
        assertEquals("second", ruleset.matchFirst(tree(node(text = "second"), node(text = "first blocked")))?.intent)
        assertNull(ruleset.matchFirst(tree(node(text = "unrelated"))))
    }

    @Test
    fun `an unbranched rule still applies its reject (#1222)`() {
        val rule = """
            [{
              "id": "test.screen.unbranched_reject",
              "priority": 9001,
              "reject": [ { "exists": { "hasText": "blocked" } } ],
              "require": { "exists": { "hasText": "match" } }
            }]
        """.trimIndent()
        val ruleset = Ruleset(RuleCompiler.compileRules<UiNode>(parseJson(rule).jsonArray, RuleContext.SCREEN))

        assertNull(ruleset.matchFirst(tree(node(text = "match"), node(text = "blocked"))))
        assertEquals("unbranched_reject", ruleset.matchFirst(tree(node(text = "match")))?.intent)
    }

    // =========================================================================
    // redact block placement (#624 VET V3)
    // =========================================================================

    @Test(expected = RuleCompileException::class)
    fun `a redact block inside a branches entry is rejected (#624)`() {
        // compileBranch never reads `redact` — a branch-level redact would silently
        // no-op, so the author's PII would ship raw. Reject at compile time.
        val rule = """
            [{
              "id": "doordash.screen.branch_redact",
              "priority": 9001,
              "branches": [
                {
                  "require": { "exists": { "hasText": "x" } },
                  "redact": [ { "find": { "hasTextStartsWith": "Deliver to " }, "keepPrefix": [ "Deliver to " ] } ]
                }
              ]
            }]
        """.trimIndent()
        RuleCompiler.compileRules<UiNode>(parseJson(rule).jsonArray, RuleContext.SCREEN)
    }

    // =========================================================================
    // Rule→state contract: per-flow required fields (#762 D6)
    //
    // The production StateMachineContract.REQUIRED_FIELDS_BY_FLOW is empirically
    // EMPTY today (every task:* flow has a legitimately parse-less shipped rule,
    // incl. the deliberately-PII-free GoPuff bin-scan branch), so the end-to-end
    // compileRules path can't trip it. The check itself is unit-tested against a
    // synthetic required set — validateFlowFields takes `required` as a parameter
    // for exactly this reason.
    // =========================================================================

    @Test(expected = RuleCompileException::class)
    fun `validateFlowFields rejects a flow missing a required parse field (#762 D6)`() {
        RuleCompiler.validateFlowFields(
            flowWire = "task:pickup:navigation",
            required = setOf("storeName"),
            declaredFields = setOf("phase", "subFlow"),
            ruleId = "test.screen.pickup_nav",
        )
    }

    @Test(expected = RuleCompileException::class)
    fun `validateFlowFields rejects a NO-parse-block rule for a flow with required fields (#762 D6)`() {
        // The pre-#762 gap: validateShapeFields only ran when parseAs != null, so a
        // task-flow rule with no parse block got zero validation. Empty declaredFields
        // IS the no-parse-block case at the call site.
        RuleCompiler.validateFlowFields(
            flowWire = "task:pickup:navigation",
            required = setOf("storeName"),
            declaredFields = emptySet(),
            ruleId = "test.screen.parseless",
        )
    }

    @Test
    fun `validateFlowFields passes when required fields are declared`() {
        RuleCompiler.validateFlowFields(
            flowWire = "task:pickup:navigation",
            required = setOf("storeName"),
            declaredFields = setOf("storeName", "phase"),
            ruleId = "test.screen.good",
        )
    }

    @Test
    fun `validateFlowFields is a no-op for a flow with no contract entry or no flow`() {
        RuleCompiler.validateFlowFields("task:dropoff:arrived", null, emptySet(), "test.rule")
        RuleCompiler.validateFlowFields("task:dropoff:arrived", emptySet(), emptySet(), "test.rule")
        RuleCompiler.validateFlowFields(null, setOf("storeName"), emptySet(), "test.rule")
    }

    @Test
    fun `a parse-less screen rule with a task flow compiles under the (empty) production contract`() {
        // Backfill guarantee: the shipped shape — e.g. the GoPuff bin-scan branch, which
        // deliberately has NO parse (no PII) and emits task:pickup:arrived — stays legal.
        val ruleJson = """[{
            "id": "test.screen.binscan_like",
            "priority": 10,
            "state": { "flow": "task:pickup:arrived" },
            "require": { "exists": { "hasText": "Pickup steps" } }
        }]"""
        val rules = RuleCompiler.compileRules<UiNode>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.SCREEN,
        )
        assertEquals(1, rules.size)
    }

    // =========================================================================
    // Rule→state contract: effect-bearing notification intents (#762 D1)
    // =========================================================================

    @Test
    fun `notification rule with an effect-bearing intent but no parse fields is rejected (#762 D1)`() {
        // The live drift shape: uber.notification.tip_received relabeled to additional_tip
        // with `parse: { as: "notification" }` and no fields — recognized, then silently
        // dropped by the effect guard. Must die at compile instead. The violation is
        // isolable (non-sensitive) so compileRules SKIPS the rule rather than the file.
        val ruleJson = """[{
            "id": "test.notification.tip_no_fields",
            "priority": 10,
            "intent": "additional_tip",
            "require": { "titleMatchesRegex": "received a \\$\\d" },
            "parse": { "as": "notification" }
        }]"""
        val compiled = RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        )
        assertTrue("the under-parsed effect-intent rule must be skipped, not compiled", compiled.isEmpty())
    }

    @Test(expected = RuleCompileException::class)
    fun `effect-bearing intent missing a SUBSET of required fields throws (#762 D1)`() {
        RuleCompiler.validateEffectIntentFields(
            intent = "additional_tip",
            declaredFields = setOf("amount", "storeName"), // deliveredAt missing
            ruleId = "test.notification.partial",
        )
    }

    @Test
    fun `notification rule with an effect-bearing intent and all required fields compiles`() {
        // Mirrors the working doordash.notification.additional_tip shape.
        val ruleJson = """[{
            "id": "test.notification.tip_full",
            "priority": 10,
            "intent": "additional_tip",
            "require": { "anyFieldMatchesRegex": "added \\$(\\d+\\.\\d{2}) tip" },
            "parse": {
                "as": "notification",
                "fields": {
                    "amount": { "from": "fullString", "find": "\\$(\\d+\\.\\d{2})", "group": 1, "transform": "parseCurrency" },
                    "storeName": { "from": "fullString", "find": "past (.+?) order delivered", "group": 1, "transform": "trim" },
                    "deliveredAt": { "from": "fullString", "find": "delivered at (.+)", "group": 1, "transform": "trim" }
                }
            }
        }]"""
        val rules = RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        )
        assertEquals(1, rules.size)
    }

    @Test
    fun `notification rule with an UNKNOWN intent and no fields compiles - informational (#762 D1)`() {
        // Unknown intents are informational by construction and must stay legal — rejecting
        // them would break OTA/data-driven recognition (a future ruleset must be free to
        // introduce new informational intents without an app change).
        val ruleJson = """[{
            "id": "test.notification.tip_received_informational",
            "priority": 10,
            "intent": "tip_received",
            "require": { "titleMatchesRegex": "received a \\$\\d" },
            "parse": { "as": "notification" }
        }]"""
        val rules = RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        )
        assertEquals(1, rules.size)
    }

    @Test
    fun `effect-intent contract applies per BRANCH - an under-parsed branch is caught (#762 D1)`() {
        // Branch parse inheritance: a branch inherits the rule-level parse unless it overrides.
        // A branch that overrides with a field-less parse while declaring the effect intent
        // must be rejected (isolable → rule skipped).
        val ruleJson = """[{
            "id": "test.notification.branchy_tip",
            "priority": 10,
            "branches": [
                {
                    "intent": "additional_tip",
                    "require": { "titleContains": "tip" },
                    "parse": { "as": "notification" }
                }
            ]
        }]"""
        val compiled = RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        )
        assertTrue("the under-parsed branch must skip the rule", compiled.isEmpty())
    }

    @Test
    fun `a top-level redact on a branched rule still compiles (#624)`() {
        // The reject is scoped to branches[] entries; a whole-rule top-level redact
        // is the #598 mechanism and must keep compiling.
        val rule = """
            [{
              "id": "doordash.screen.toplevel_redact",
              "priority": 9002,
              "redact": [ { "find": { "hasTextStartsWith": "Deliver to " }, "keepPrefix": [ "Deliver to " ] } ],
              "branches": [
                { "require": { "exists": { "hasText": "x" } } }
              ]
            }]
        """.trimIndent()
        val compiled = RuleCompiler.compileRules<UiNode>(parseJson(rule).jsonArray, RuleContext.SCREEN)
        assertFalse("top-level redact must compile onto the rule", compiled.single().redact.isEmpty())
    }

    // =========================================================================
    // plainMask must be a real boolean (#987 review)
    // =========================================================================

    private fun notifRuleWithPlainMask(value: String) {
        val ruleJson = """[{
            "id": "doordash.notification.earnings_deposit",
            "priority": 26,
            "intent": "earnings_deposit",
            "require": { "anyFieldContains": "have been deposited" },
            "redact": { "text": { "keepPrefix": ["Your Dasher earnings for "], "plainMask": $value } }
        }]"""
        RuleCompiler.compileRules<RawNotificationData>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.NOTIFICATION,
        )
    }

    private fun screenRuleWithPlainMask(value: String) {
        val ruleJson = """[{
            "id": "doordash.screen.x",
            "priority": 500,
            "intent": "x",
            "require": { "exists": { "hasIdSuffix": "host" } },
            "redact": [ { "find": { "hasIdSuffix": "note" }, "plainMask": $value } ]
        }]"""
        RuleCompiler.compileRules<UiNode>(
            Json.parseToJsonElement(ruleJson).jsonArray, RuleContext.SCREEN,
        )
    }

    @Test
    fun `plainMask true and false compile at both redact sites`() {
        notifRuleWithPlainMask("true"); notifRuleWithPlainMask("false")
        screenRuleWithPlainMask("true"); screenRuleWithPlainMask("false")
    }

    @Test(expected = RuleCompileException::class)
    fun `a numeric plainMask is rejected on a notification redact — a silent false re-enables the hash oracle`() {
        notifRuleWithPlainMask("1")
    }

    @Test(expected = RuleCompileException::class)
    fun `a string plainMask is rejected on a notification redact`() {
        notifRuleWithPlainMask("\"true\"")
    }

    @Test(expected = RuleCompileException::class)
    fun `a null plainMask is rejected on a notification redact`() {
        notifRuleWithPlainMask("null")
    }

    @Test(expected = RuleCompileException::class)
    fun `a string plainMask is rejected on a screen redact entry too`() {
        screenRuleWithPlainMask("\"true\"")
    }
}
