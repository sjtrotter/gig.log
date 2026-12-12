package cloud.trotter.log.gig.core.pipeline

import cloud.trotter.log.gig.core.pipeline.accessibility.TreeSnapshot
import cloud.trotter.log.gig.core.pipeline.rules.JsonRuleInterpreter
import cloud.trotter.log.gig.core.pipeline.rules.RuleGeneration
import cloud.trotter.log.gig.core.pipeline.rules.RuleCompiler
import cloud.trotter.log.gig.core.pipeline.rules.RuleContext
import cloud.trotter.log.gig.core.pipeline.rules.Ruleset
import cloud.trotter.log.gig.domain.capture.ReplayMetadata
import cloud.trotter.log.gig.domain.capture.ReplayMetadataProvider
import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.notification.RawNotificationData
import cloud.trotter.log.gig.domain.pipeline.ParseShortfall
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

/**
 * #1036 — a rule that MATCHED while its declared parse yielded nothing must be LOUD.
 *
 * The failure this pins: DoorDash 8.93.7 removed the view ids every money parse anchored on. The
 * rules kept matching (their `require` anchors are text), every parse died, and nothing in the
 * pipeline could tell that apart from "matched, and there was nothing to parse" — so it ran for
 * weeks and only a desk analysis found it. The frozen golden corpus structurally cannot see it
 * (#1029): it is still the old UI, where the ids resolve.
 *
 * These cases pin the DETECTION (which shapes count as unresolved, which never trip) on the
 * classifier, which is where the evidence is gathered. The counting/WARN grain lives in
 * [PipelineStatsTest] because the census is taken post-admission, in the pipelines.
 */
class ParseShortfallLoudnessTest {

    private val doordash = "com.doordash.driverapp"

    // ── Fixtures ────────────────────────────────────────────────────────

    private fun screenRuleset(vararg ruleJson: String): Ruleset<UiNode> =
        Ruleset(
            RuleCompiler.compileRules(
                Json.parseToJsonElement("[${ruleJson.joinToString(",")}]").jsonArray,
                RuleContext.SCREEN,
            ),
        )

    private fun classifier(
        screens: Ruleset<UiNode> = Ruleset(emptyList()),
        notifications: Ruleset<RawNotificationData> = Ruleset(emptyList()),
    ) = ObservationClassifier(
        mock<JsonRuleInterpreter> {
            on { generation } doReturn RuleGeneration(screens = screens, notifications = notifications)
        },
        mock<ReplayMetadataProvider> { on { current() } doReturn ReplayMetadata.EMPTY },
        PlatformAppVersions.NONE,
    )

    /** The surface the rules below match on: a summary with no id-bearing money nodes. */
    private fun summaryTree(): UiNode {
        val tree = UiNode(
            text = null,
            // #1149 R1: a tap target must have an action owner — the bound summary row takes a click.
            children = mutableListOf(UiNode(text = "Dash summary", isClickable = true), UiNode(text = "Total: \$42.00")),
        )
        tree.restoreParents()
        return tree
    }

    private fun screenEvent(tree: UiNode = summaryTree()) = PipelineEvent.Screen(
        timestamp = 1_000L,
        tree = tree,
        snapshot = TreeSnapshot(tree = tree, packageName = doordash),
        packageName = doordash,
    )

    private fun shortfallsFor(vararg ruleJson: String): List<ParseShortfall> =
        classifier(screens = screenRuleset(*ruleJson)).classify(screenEvent()).parseShortfalls

    /** A rule whose text anchor still matches while every id-anchored field is gone — the rot. */
    private val rottedRule = """{
        "id": "doordash.screen.delivery_summary_expanded",
        "priority": 10,
        "require": { "allTextContains": "Dash summary" },
        "parse": {
            "fields": {
                "totalPay": { "find": { "hasIdExact": "summary_total_pay" }, "read": "text" },
                "basePay": { "find": { "hasIdExact": "summary_base_pay" }, "read": "text" }
            }
        }
    }"""

    // ── #1093: an OPTIONAL bind that resolves nothing is the third trigger ──

    /** The receipt's shape after 8.93.7: the parse still reads, the id the bind anchors on is gone. */
    private val deadOptionalBindRule = """{
        "id": "doordash.screen.delivery_summary_collapsed",
        "priority": 10,
        "require": { "allTextContains": "Dash summary" },
        "enables": ["expand_earnings"],
        "bind": { "expandButton": { "find": { "hasIdExact": "expandable_view" }, "optional": true } },
        "parse": { "fields": {
            "totalPay": { "find": { "hasTextContaining": "Total" }, "read": "text" }
        } }
    }"""

    @Test
    fun `an optional bind that resolves no node is reported by bind name while the parse stays healthy`() {
        val shortfalls = shortfallsFor(deadOptionalBindRule)

        assertEquals(1, shortfalls.size)
        val s = shortfalls.single()
        assertEquals("doordash.screen.delivery_summary_collapsed", s.ruleId)
        assertEquals(listOf("expandButton"), s.unresolvedOptionalBindings)
        assertEquals("the parse resolved, so the #1036 half must not fire", 0, s.allNullFieldCount)
        assertTrue(s.nullRequiredFields.isEmpty())
        assertFalse(s.hasParseTrigger)
        assertFalse(s.isEmpty)
    }

    @Test
    fun `an optional bind that resolves reports nothing`() {
        val rule = deadOptionalBindRule.replace(""""hasIdExact": "expandable_view"""", """"hasTextContaining": "Dash summary"""")
        assertTrue(shortfallsFor(rule).isEmpty())
    }

    @Test
    fun `a dead optional bind does not change recognition`() {
        val obs = classifier(screens = screenRuleset(deadOptionalBindRule)).classify(screenEvent())
        assertEquals("doordash.screen.delivery_summary_collapsed", obs.ruleId)
        assertTrue("no target is exposed for a bind that resolved nothing", obs.targets.isEmpty())
    }

    // ── The total-rot trigger ───────────────────────────────────────────

    @Test
    fun `a matched rule whose every evidence field is unresolved reports a shortfall`() {
        val shortfalls = shortfallsFor(rottedRule)

        assertEquals(1, shortfalls.size)
        assertEquals("doordash.screen.delivery_summary_expanded", shortfalls.single().ruleId)
        assertEquals(2, shortfalls.single().allNullFieldCount)
        assertTrue(shortfalls.single().nullRequiredFields.isEmpty())
    }

    @Test
    fun `recognition itself is untouched — the frame still classifies exactly as before`() {
        val obs = classifier(screens = screenRuleset(rottedRule)).classify(screenEvent())

        assertEquals("delivery_summary_expanded", obs.target)
        assertEquals("doordash.screen.delivery_summary_expanded", obs.ruleId)
    }

    // ── R1: the never-null shapes the first cut was blind to ────────────

    @Test
    fun `an each field that finds nothing counts as unresolved, not as a value`() {
        // The finding that made this signal matter: `each`/`findAll` return an EMPTY LIST, not
        // null, so a null check read them as "parsed fine" — and they are exactly the fields the
        // money surfaces carry (`payLineItems`, `orders`). One such field pinned the whole rule
        // silent forever.
        val rule = """{
            "id": "doordash.screen.summary_line_items",
            "priority": 11,
            "require": { "allTextContains": "Dash summary" },
            "parse": { "fields": {
                "payLineItems": {
                    "each": { "hasIdExact": "line_item_row" },
                    "extract": { "label": { "find": { "hasIdExact": "label" }, "read": "text" } }
                }
            } }
        }"""

        val shortfalls = shortfallsFor(rule)

        assertEquals(1, shortfalls.size)
        assertEquals(1, shortfalls.single().allNullFieldCount)
    }

    @Test
    fun `a constant beside a dead extraction cannot mask the rot`() {
        // Why constants are EXCLUDED from the evidence set rather than merely tolerated: one
        // always-non-null field would otherwise keep "every field is unresolved" false forever.
        val rule = """{
            "id": "doordash.screen.summary_mixed",
            "priority": 12,
            "require": { "allTextContains": "Dash summary" },
            "parse": { "fields": {
                "isExpanded": { "literal": true },
                "kind": "summary",
                "seenTotals": { "presence": { "exists": { "hasIdExact": "totals_container" } } },
                "totalPay": { "find": { "hasIdExact": "summary_total_pay" }, "read": "text" }
            } }
        }"""

        val shortfalls = shortfallsFor(rule)

        assertEquals(1, shortfalls.size)
        assertEquals("only the one extractable field counts", 1, shortfalls.single().allNullFieldCount)
    }

    @Test
    fun `a rule whose fields all always resolve never trips`() {
        // Every never-null shape in one rule: a literal, a bare primitive, a presence check, an
        // `else`-bearing conditionalEnum, and a fallback-bearing extraction. None of them can
        // evidence anything about the frame, so this rule must be structurally unable to trip.
        val rule = """{
            "id": "doordash.screen.summary_constants",
            "priority": 13,
            "require": { "allTextContains": "Dash summary" },
            "parse": { "fields": {
                "isExpanded": { "literal": true },
                "kind": "summary",
                "seenTotals": { "presence": { "exists": { "hasIdExact": "totals_container" } } },
                "mode": { "conditionalEnum": [
                    { "if": { "exists": { "hasIdExact": "time_mode_on" } }, "then": "ByTime" },
                    { "else": "PerOffer" }
                ] },
                "zone": { "find": { "hasIdExact": "zone_name" }, "read": "text", "fallback": "unknown" }
            } }
        }"""

        val obs = classifier(screens = screenRuleset(rule)).classify(screenEvent())

        assertEquals(
            "guards against a vacuous pass — the rule really did match this frame",
            "doordash.screen.summary_constants",
            obs.ruleId,
        )
        assertTrue(obs.parseShortfalls.isEmpty())
    }

    @Test
    fun `a parse that resolves never trips`() {
        val rule = """{
            "id": "doordash.screen.summary_ok",
            "priority": 14,
            "require": { "allTextContains": "Dash summary" },
            "parse": { "fields": {
                "totalPay": { "find": { "hasTextStartsWith": "Total" }, "read": "text" }
            } }
        }"""

        val obs = classifier(screens = screenRuleset(rule)).classify(screenEvent())

        assertEquals("doordash.screen.summary_ok", obs.ruleId)
        assertTrue(obs.parseShortfalls.isEmpty())
    }

    @Test
    fun `a rule with no parse block never trips`() {
        val rule = """{
            "id": "doordash.screen.summary_bare",
            "priority": 15,
            "require": { "allTextContains": "Dash summary" }
        }"""

        val obs = classifier(screens = screenRuleset(rule)).classify(screenEvent())

        assertEquals("doordash.screen.summary_bare", obs.ruleId)
        assertTrue(
            "no declared evidence means nothing was claimed, so nothing can be missing",
            obs.parseShortfalls.isEmpty(),
        )
    }

    // ── R2: partial rot on a shape-required field ───────────────────────

    @Test
    fun `a shape-required field left null trips even while other fields parse`() {
        // The 8.93.7 receipt looked like this ONE RELEASE before it went totally dead: the sheet
        // still parsed its store, and only the money was gone.
        val rule = """{
            "id": "doordash.screen.delivery_receipt",
            "priority": 16,
            "require": { "allTextContains": "Dash summary" },
            "parse": {
                "as": "post_task",
                "fields": {
                    "totalPay": { "find": { "hasIdExact": "receipt_total" }, "read": "text" },
                    "storeName": { "find": { "hasTextStartsWith": "Total" }, "read": "text" }
                }
            }
        }"""

        val shortfalls = shortfallsFor(rule)

        assertEquals(1, shortfalls.size)
        assertEquals(
            "the total-rot arm did NOT fire — storeName parsed",
            0,
            shortfalls.single().allNullFieldCount,
        )
        assertEquals(listOf("totalPay"), shortfalls.single().nullRequiredFields)
    }

    // ── R5: a matched-then-skipped branch still reports ─────────────────

    @Test
    fun `a branch discarded by its own Skip validator still reports its shortfall`() {
        // The nastiest shape: the rotted branch matches, parses nothing, its validator skips it,
        // and a lower-priority text rule claims the frame — so without this the rot leaves no
        // trace anywhere, and the frame looks perfectly recognized.
        val rotted = """{
            "id": "doordash.screen.summary_skipped",
            "priority": 17,
            "require": { "allTextContains": "Dash summary" },
            "parse": { "fields": {
                "totalPay": { "find": { "hasIdExact": "summary_total_pay" }, "read": "text" }
            } },
            "validate": [ { "assert": "fieldNotNull", "field": "totalPay", "onFail": "skip" } ]
        }"""
        val fallbackRule = """{
            "id": "doordash.screen.summary_text_only",
            "priority": 18,
            "require": { "allTextContains": "Dash summary" }
        }"""

        val obs = classifier(screens = screenRuleset(rotted, fallbackRule)).classify(screenEvent())

        assertEquals(
            "the frame looks perfectly recognized — by the OTHER rule",
            "doordash.screen.summary_text_only",
            obs.ruleId,
        )
        assertEquals(listOf("doordash.screen.summary_skipped"), obs.parseShortfalls.map { it.ruleId })
    }

    // ── #1560: the shortfall carries its shape and whether its branch was skipped ──

    /** An offer rule whose id-anchored pay resolves nothing on the summary tree. */
    private fun offerRule(withSkipValidator: Boolean): String {
        val validate = if (withSkipValidator) {
            """, "validate": [ { "assert": "fieldNotNull", "field": "payAmount", "onFail": "skip" } ]"""
        } else {
            ""
        }
        return """{
            "id": "doordash.screen.offer_rotted",
            "priority": 19,
            "require": { "allTextContains": "Dash summary" },
            "parse": {
                "as": "offer",
                "fields": {
                    "payAmount": { "find": { "hasIdExact": "offer_pay" }, "read": "text" },
                    "distance": { "find": { "hasTextStartsWith": "Total" }, "read": "text" },
                    "deliveryTimeText": { "find": { "hasTextStartsWith": "Total" }, "read": "text" }
                }
            }$validate
        }"""
    }

    @Test
    fun `a skipped offer branch reports its shape and that it was skipped, and the frame is UNKNOWN`() {
        val obs = classifier(screens = screenRuleset(offerRule(withSkipValidator = true))).classify(screenEvent())

        val s = obs.parseShortfalls.single()
        assertEquals("doordash.screen.offer_rotted", s.ruleId)
        assertEquals("offer", s.shape)
        assertTrue(s.branchSkipped)
        assertEquals(listOf("payAmount"), s.nullRequiredFields)
        assertEquals(UNKNOWN_TARGET, obs.target)
    }

    @Test
    fun `the same offer branch without the validator claims the frame and is not skipped`() {
        val obs = classifier(screens = screenRuleset(offerRule(withSkipValidator = false))).classify(screenEvent())

        val s = obs.parseShortfalls.single()
        assertEquals("offer", s.shape)
        assertFalse(s.branchSkipped)
        assertEquals("doordash.screen.offer_rotted", obs.ruleId)
    }

    // ── #1049: an `optional` field is a designed absence, not evidence ──

    @Test
    fun `a rule whose every extracted field is optional and empty reports no parse trigger`() {
        val rule = """{
            "id": "doordash.screen.summary_optional",
            "priority": 20,
            "require": { "allTextContains": "Dash summary" },
            "parse": { "fields": {
                "spotSaveDeadline": { "find": { "hasIdExact": "spot_saved" }, "read": "text", "optional": true },
                "payLineItems": {
                    "each": { "hasIdExact": "line_item_row" },
                    "extract": { "label": { "find": { "hasIdExact": "label" }, "read": "text" } },
                    "optional": true
                }
            } }
        }"""

        val obs = classifier(screens = screenRuleset(rule)).classify(screenEvent())

        assertEquals("doordash.screen.summary_optional", obs.ruleId)
        assertTrue(obs.parseShortfalls.isEmpty())
    }

    @Test
    fun `a resolved optional field cannot hide a dead field beside it`() {
        val rule = """{
            "id": "doordash.screen.summary_half_optional",
            "priority": 21,
            "require": { "allTextContains": "Dash summary" },
            "parse": { "fields": {
                "note": { "find": { "hasTextStartsWith": "Total" }, "read": "text", "optional": true },
                "totalPay": { "find": { "hasIdExact": "summary_total_pay" }, "read": "text" }
            } }
        }"""

        val s = shortfallsFor(rule).single()

        assertEquals("only the non-optional field is evidence", 1, s.allNullFieldCount)
        assertTrue(s.hasParseTrigger)
    }

    @Test
    fun `a skipped branch still reports its null required field beside an optional one`() {
        val rule = """{
            "id": "doordash.screen.offer_optional_time",
            "priority": 22,
            "require": { "allTextContains": "Dash summary" },
            "parse": {
                "as": "offer",
                "fields": {
                    "payAmount": { "find": { "hasIdExact": "offer_pay" }, "read": "text" },
                    "distance": { "find": { "hasTextStartsWith": "Total" }, "read": "text" },
                    "deliveryTimeText": { "find": { "hasIdExact": "offer_time" }, "read": "text", "optional": true }
                }
            },
            "validate": [ { "assert": "fieldNotNull", "field": "payAmount", "onFail": "skip" } ]
        }"""

        val s = shortfallsFor(rule).single()

        assertEquals(listOf("payAmount"), s.nullRequiredFields)
        assertTrue(s.branchSkipped)
        assertEquals("distance parsed, so the total arm stays quiet", 0, s.allNullFieldCount)
    }

    @Test
    fun `an unresolved optional bind still reports beside an all-optional parse`() {
        val rule = """{
            "id": "doordash.screen.delivery_summary_collapsed",
            "priority": 23,
            "require": { "allTextContains": "Dash summary" },
            "enables": ["expand_earnings"],
            "bind": { "expandButton": { "find": { "hasIdExact": "expandable_view" }, "optional": true } },
            "parse": { "fields": {
                "totalPay": { "find": { "hasIdExact": "summary_total_pay" }, "read": "text", "optional": true }
            } }
        }"""

        val s = shortfallsFor(rule).single()

        assertEquals(listOf("expandButton"), s.unresolvedOptionalBindings)
        assertEquals(0, s.allNullFieldCount)
        assertFalse(s.hasParseTrigger)
    }

    // ── The second parse-bearing path ───────────────────────────────────

    @Test
    fun `a notification rule whose wording moved trips the same signal`() {
        val rule = """{
            "id": "doordash.notification.order_ready",
            "priority": 10,
            "require": { "titleContains": "Order" },
            "parse": { "fields": {
                "storeName": { "from": "text", "find": "ready at (.+)$", "group": 1 }
            } }
        }"""
        val ruleset = Ruleset<RawNotificationData>(
            RuleCompiler.compileRules(
                Json.parseToJsonElement("[$rule]").jsonArray,
                RuleContext.NOTIFICATION,
            ),
        )
        val raw = RawNotificationData(
            title = "Order update",
            text = "Your pickup is waiting",
            bigText = null,
            tickerText = null,
            packageName = doordash,
            postTime = 5_000L,
            isClearable = true,
        )

        val obs = classifier(notifications = ruleset)
            .classify(PipelineEvent.Notification(raw.postTime, raw))

        assertEquals(
            "push wording rots the same way a view id does — same rule-id-keyed signal",
            listOf("doordash.notification.order_ready"),
            obs.parseShortfalls.map { it.ruleId },
        )

        val optional = rule.replace(""""group": 1 }""", """"group": 1, "optional": true }""")
        val optionalRuleset = Ruleset<RawNotificationData>(
            RuleCompiler.compileRules(Json.parseToJsonElement("[$optional]").jsonArray, RuleContext.NOTIFICATION),
        )
        val quiet = classifier(notifications = optionalRuleset).classify(PipelineEvent.Notification(raw.postTime, raw))
        assertEquals("doordash.notification.order_ready", quiet.ruleId)
        assertTrue("an optional push field is a designed absence", quiet.parseShortfalls.isEmpty())
    }
}
