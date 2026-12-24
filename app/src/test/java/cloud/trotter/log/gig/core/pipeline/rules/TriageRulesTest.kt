package cloud.trotter.log.gig.core.pipeline.rules

import cloud.trotter.log.gig.domain.model.accessibility.UiNode
import cloud.trotter.log.gig.domain.model.notification.RawNotificationData
import cloud.trotter.log.gig.domain.state.Flow
import cloud.trotter.log.gig.domain.state.SessionIntent
import cloud.trotter.log.gig.test.util.TestRulesetFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Integration tests for the recognition rules added from the 2026-05 UNKNOWN
 * capture triage (see docs/capture-analysis/2026-05-unknown-triage.md).
 *
 * Like [DefaultRulesIntegrationTest], these compile the production rule JSON
 * (doordash.json / uber.json) and run the real rulesets against minimal,
 * synthetic fixtures — no captured PII. Each positive assertion also doubles
 * as a collision check: where several rules share a notification channel or a
 * screen anchor, asserting the *specific* intent proves priority ordering and
 * reject clauses route the input correctly.
 */
class TriageRulesTest {

    private lateinit var screenRuleset: Ruleset<UiNode>
    private lateinit var clickRuleset: Ruleset<UiNode>
    private lateinit var notificationRuleset: Ruleset<RawNotificationData>

    @Before
    fun loadRules() {
        val dir = File(TestRulesetFactory.rulesDir)
        val allScreens = mutableListOf<CompiledRule<UiNode>>()
        val allClicks = mutableListOf<CompiledRule<UiNode>>()
        val allNotifications = mutableListOf<CompiledRule<RawNotificationData>>()
        dir.listFiles { f -> f.extension == "json" }?.forEach { file ->
            val root = Json.parseToJsonElement(file.readText()).jsonObject
            root["screens"]?.jsonArray
                ?.let { allScreens += RuleCompiler.compileRules<UiNode>(it, RuleContext.SCREEN) }
            root["clicks"]?.jsonArray
                ?.let { allClicks += RuleCompiler.compileRules<UiNode>(it, RuleContext.CLICK) }
            root["notifications"]?.jsonArray
                ?.let { allNotifications += RuleCompiler.compileRules<RawNotificationData>(it, RuleContext.NOTIFICATION) }
        }
        screenRuleset = Ruleset(allScreens)
        clickRuleset = Ruleset(allClicks)
        notificationRuleset = Ruleset(allNotifications)
    }

    private fun notif(tree: RawNotificationData) = notificationRuleset.matchFirst(tree)?.intent
    private fun screen(tree: UiNode) = screenRuleset.matchFirst(tree)?.intent
    private fun click(node: UiNode, screenTarget: String? = null) =
        clickRuleset.matchFirst(node, screenTarget = screenTarget)?.intent

    // =========================================================================
    // Notifications — channel-keyed recognition
    // =========================================================================

    @Test
    fun `new_order — by new-order-v2 channel (title is 'New Delivery!')`() {
        assertEquals(
            "new_order",
            notif(raw(channelId = "dasher-notification-channel-new-order-v2", title = "New Delivery!", text = "New order: go to Chipotle")),
        )
    }

    @Test
    fun `customer_message — by in-app-chat channel (per-customer title)`() {
        assertEquals(
            "customer_message",
            notif(raw(channelId = "dasher-notification-channel-inapp-chat", title = "Message from Jennifer", text = "thank you")),
        )
    }

    @Test
    fun `order_ready — delivery-update channel + 'ready for pickup'`() {
        assertEquals(
            "order_ready_for_pickup",
            notif(raw(channelId = "dasher-notification-channel-delivery-update", title = "Delivery Update", text = "the order is ready for pickup at the store")),
        )
    }

    @Test
    fun `missed_delivery — delivery-update channel + title`() {
        assertEquals(
            "missed_delivery",
            notif(raw(channelId = "dasher-notification-channel-delivery-update", title = "Missed Delivery", text = "you missed a delivery opportunity")),
        )
    }

    @Test
    fun `earnings_deposit vs crimson_balance — same 'messages' channel, split by text`() {
        assertEquals(
            "earnings_deposit",
            notif(raw(channelId = "dasher-notification-messages", title = "Dasher", text = "your dasher earnings for \$40 have been deposited to your DoorDash Crimson account.")),
        )
        // #599: the balance notification is pledge-blocked — it must classify as the
        // SENSITIVE intent (whose parse drops it at the shared content gate), never
        // the old recognize+capture intent.
        assertEquals(
            "sensitive.crimson_balance",
            notif(raw(channelId = "dasher-notification-messages", title = "You're building momentum", text = "your DoorDash Crimson savings jar balance is now \$100")),
        )
    }

    @Test
    fun `appboy channel — specific rules beat the marketing catch-all`() {
        assertEquals(
            "transfer_complete",
            notif(raw(channelId = "com_appboy_default_notification_channel", title = "Transfer complete.", text = "funds will arrive shortly")),
        )
        assertEquals(
            "severe_weather",
            notif(raw(channelId = "com_appboy_default_notification_channel", title = "A severe weather warning has been detected in your area")),
        )
        // anything else on the Braze channel falls through to the catch-all
        assertEquals(
            "marketing_promo",
            notif(raw(channelId = "com_appboy_default_notification_channel", title = "Earn an extra \$85 this week!")),
        )
    }

    @Test
    fun `dash-update channel — arrived vs verification vs demand, split by title`() {
        assertEquals(
            "arrived_in_zone",
            notif(raw(channelId = "dasher-notification-channel-dash-update", title = "You have arrived", text = "tap here or return to the dasher app to look for more orders")),
        )
        assertEquals(
            "order_verification_warning",
            notif(raw(channelId = "dasher-notification-channel-dash-update", title = "Confirm you have the right order", text = "the receipt you uploaded may not match")),
        )
        assertEquals(
            "demand_nudge",
            notif(raw(channelId = "dasher-notification-channel-dash-update", title = "Update!", text = "TX: northwest san antonio is busy for shop and deliver right now")),
        )
    }

    @Test
    fun `demand_nudge — legacy 'Dash now' title still matches (regression)`() {
        assertEquals("demand_nudge", notif(raw(title = "Dash now in your area")))
    }

    // #1090 — the paused-dash push is recognized INFORMATIONALLY (no flow, no modeHint): it carries no
    // countdown, so it must never drive the pause-safety timing; the screen stays the authority.
    @Test
    fun `dash_paused — the dash-update channel's paused push is informational only (#1090)`() {
        // Field-pinned to the fielded envelope (pull 2026-09-07, `…08-44-25-186__doordash__notification__UNKNOWN__87397c`):
        // channel `dasher-notification-channel-dash-update`, title "Dash Update!", and the SAME sentence in
        // text / bigText / tickerText; only the dasher's first name is replaced.
        val sentence = "Hey Sam! Your current dash has been paused"
        val push = RawNotificationData(
            title = "Dash Update!", text = sentence, bigText = sentence, tickerText = sentence,
            packageName = "com.doordash.driverapp", postTime = 0L, isClearable = true,
            channelId = "dasher-notification-channel-dash-update",
        )
        val r = notificationRuleset.matchFirst(push)
        assertEquals("dash_paused", r?.intent)
        assertNull("informational: no flow", r?.flow)
        assertNull("informational: no modeHint", r?.modeHint)
        // Collision coverage: a dash-update push that DOES contain the new anchor but carries a
        // higher-priority sibling's title still routes to that sibling (lower number wins).
        assertEquals(
            "arrived_in_zone",
            notif(raw(channelId = "dasher-notification-channel-dash-update", title = "You have arrived", text = "Your dash has been paused while you were away")),
        )
    }

    @Test
    fun `dash_status_ongoing — foreground status channel`() {
        assertEquals(
            "dash_status_ongoing",
            notif(raw(channelId = "dasher-notification-channel-status", title = "DoorDash Driver Dash", text = "You're still dashing. Location updates will be sent")),
        )
    }

    @Test
    fun `insight_achievement — new-insight channel`() {
        assertEquals(
            "insight_achievement",
            notif(raw(channelId = "dasher-notification-channel-new-insight", title = "Order accuracy streak")),
        )
    }

    @Test
    fun `unrecognized notification still returns null`() {
        assertNull(notif(raw(title = "Totally unrelated", text = "nothing matches this")))
    }

    // =========================================================================
    // Screens — new rules + broadenings (positive + collision/regression)
    // =========================================================================

    @Test
    fun `timeline — task-list scroll state now matches (broadening)`() {
        assertEquals(
            "timeline",
            screen(tree(node(text = "Current dash"), node(text = "Current task"), node(text = "Deliver to Gregory S"))),
        )
    }

    @Test
    fun `timeline — no longer asserts flow idle (the transient-idle bug)`() {
        assertNull(screenRuleset.matchFirst(tree(node(text = "Dash ends at 18:30"), node(text = "Pause orders")))?.flow)
    }

    @Test
    fun `pickup_pre_arrival — expanded bottom-sheet detail now matches (broadening)`() {
        assertEquals(
            "pickup_pre_arrival",
            screen(tree(node(id = "user_name_label", text = "Pickup from"), node(id = "bottom_sheet_container"))),
        )
    }

    @Test
    fun `nav_arriving — 'Arriving soon' header variant`() {
        assertEquals(
            "nav_arriving",
            screen(tree(node(id = "bottom_sheet_arrived_header_v2", text = "Arriving soon"))),
        )
    }

    @Test
    fun `nav_arriving — rejects the full-nav variant (task_title present stays navigation)`() {
        // The full 'Arriving soon' nav frame carries bottom_sheet_task_title; the
        // reject keeps it out of nav_arriving so pickup/dropoff_navigation (which
        // own the task context + flow) win and arrival logic is undisturbed.
        assertNotEquals(
            "nav_arriving",
            screen(tree(
                node(id = "arriving_at_subtitle", text = "Arriving at"),
                node(id = "bottom_sheet_arrived_header_v2", text = "Arriving soon"),
                node(id = "bottom_sheet_task_title", text = "Deliver to Diane B"),
            )),
        )
    }

    @Test
    fun `dropoff_photo — recognized and sets dropoff-arrived flow`() {
        val t = tree(node(id = "drop_off_workflow_host_fragment"), node(text = "Take photo of drop-off location"))
        assertEquals("dropoff_photo", screen(t))
        assertEquals("dropoff completion implies arrival", Flow.TaskDropoffArrived, screenRuleset.matchFirst(t)?.flow)
    }

    @Test
    fun `dropoff_pin_entry`() {
        assertEquals(
            "dropoff_pin_entry",
            screen(tree(node(id = "drop_off_workflow_host_fragment"), node(text = "Ask the customer for the unique 4-digit PIN"))),
        )
    }

    @Test
    fun `dropoff_handoff — at-door frame WITH the completion CTA classifies as handoff (#603)`() {
        // The genuine at-door handoff carries the completion CTA ("Mark as delivered" et al.)
        // on top of the persistent "Hand it to customer" instruction — the CTA is what makes
        // it a real arrival (task:dropoff:arrived).
        assertEquals(
            "dropoff_handoff",
            screen(
                tree(
                    node(id = "drop_off_workflow_host_fragment"),
                    node(text = "Hand it to customer"),
                    node(text = "Mark as delivered"),
                ),
            ),
        )
    }

    @Test
    fun `dropoff_handoff — the ID-check steps screen is an at-door handoff (#603 review F1)`() {
        // The ID-check / barcode-scan handoff STEPS screen is a true at-door surface but uses
        // its own CTA vocabulary ("Start scanning"/"Verify"/"Recipient signature") — none of the
        // text CTAs. It carries the arrival-only `steps_screen_content` container, so that id is a
        // valid completion-CTA discriminator (grounded arrival-only in
        // docs/capture-analysis/2026-06-dropoff-arrival-signals.md). Without this it fell to
        // UNKNOWN and the arrival edge could be lost.
        assertEquals(
            "dropoff_handoff",
            screen(
                tree(
                    node(id = "drop_off_workflow_host_fragment"),
                    node(text = "Hand it to customer"),
                    node(id = "steps_screen_content", text = "Verify recipient's identity"),
                ),
            ),
        )
    }

    @Test
    fun `dropoff_handoff — en-route frame WITHOUT a CTA is pre-arrival, not a handoff (#603)`() {
        // "Hand it to customer" is present the ENTIRE drive, so keying on it alone fired a
        // FALSE task:dropoff:arrived the instant nav started. With no completion CTA the frame
        // is still en-route and must fall through to dropoff_pre_arrival (the "Deliver to <name>"
        // + Directions/Call/Message nav card), NOT masquerade as an at-door handoff.
        val enRoute = tree(
            node(id = "drop_off_workflow_host_fragment"),
            node(text = "Hand it to customer"),
            node(text = "Deliver to Sample C"),
            node(text = "Directions"),
            node(text = "Call"),
            node(text = "Message"),
        )
        assertNotEquals(
            "an en-route frame (no completion CTA) must not classify as an at-door handoff",
            "dropoff_handoff",
            screen(enRoute),
        )
        assertEquals("dropoff_pre_arrival", screen(enRoute))
    }

    @Test
    fun `shopping_item — does NOT steal the 'Shop and Deliver' landing (reject keeps pickup_shopping)`() {
        assertEquals(
            "pickup_shopping",
            screen(tree(node(id = "fragmentContainerView_shopDeliver"), node(text = "Shop and Deliver"), node(id = "tab_layout"))),
        )
    }

    @Test
    fun `shopping_checkout`() {
        assertEquals(
            "shopping_checkout",
            screen(tree(node(id = "fragmentContainerView_genericCheckout"), node(text = "Go to any cashier lane"))),
        )
    }

    @Test
    fun `pickup_shopping — parses itemsShopped + itemsRemaining for the items-per-min metric`() {
        // "Done (N)" + "To shop (M)" are the shop-progress counters; total = N + M
        // (an add-on order just bumps both). These feed the items/min metric (#160).
        val result = screenRuleset.matchFirst(
            tree(node(text = "Shop and Deliver"), node(text = "To shop (5)"), node(text = "Done (13)")),
        )
        assertEquals("pickup_shopping", result?.intent)
        assertEquals(5, (result?.fields?.get("itemsRemaining") as Number).toInt())
        assertEquals(13, (result.fields["itemsShopped"] as Number).toInt())
    }

    @Test
    fun `dropoff_geofence_warning`() {
        assertEquals(
            "dropoff_geofence_warning",
            screen(tree(node(text = "Are you at the right location? You seem to be far away from the customer."))),
        )
    }

    @Test
    fun `side_nav_drawer does NOT shadow idle_map (drawer closed — no menu text)`() {
        assertEquals(
            "idle_map",
            screen(tree(node(desc = "Earnings Mode Switcher"), node(id = "side_nav_compose_view"))),
        )
    }

    @Test
    fun `chat_conversation — recognized and asserts NO flow (reachable from any state)`() {
        val t = tree(node(id = "ddchat_holder_base"), node(text = "Type message"))
        assertEquals("chat_conversation", screen(t))
        assertNull("chat is flow-agnostic → must not assert a flow", screenRuleset.matchFirst(t)?.flow)
    }

    @Test
    fun `chat_conversation — message_recycler_view variant`() {
        assertEquals("chat_conversation", screen(tree(node(id = "message_recycler_view"), node(text = "Sent just now"))))
    }

    @Test
    fun `dropoff_completed_confirm`() {
        assertEquals("dropoff_completed_confirm", screen(tree(node(text = "Confirm order was completed"), node(text = "Got it"))))
    }

    @Test
    fun `a pickup screen with a 'this offer' recap is NOT a delivery summary (#517)`() {
        // The Chili's 06-17 misrecognition: a live pickup screen whose stacked-offer recap row carries
        // the literal "this offer" matched delivery_summary_collapsed -> post:task -> a spurious $0
        // DELIVERY_COMPLETED. The reject on pickup chrome must now exclude it.
        assertNotEquals(
            "a pickup frame must not classify as a delivery summary",
            "delivery_summary_collapsed",
            screen(
                tree(
                    node(text = "this offer"),
                    node(text = "\$19.10"),
                    node(text = "Pickup from"),
                    node(text = "Chili's Grill & Bar"),
                    node(text = "Arrived at store"),
                ),
            ),
        )
    }

    @Test
    fun `navigation_generic — ETA path keeps flow idle (so a declined offer returns to idle)`() {
        val t = tree(node(text = "5 min"), node(text = "Exit 23"), node(text = "1.2 mi"))
        assertEquals("navigation_generic", screen(t))
        assertEquals("ETA nav must stay idle to exit the offer flow", Flow.Idle, screenRuleset.matchFirst(t)?.flow)
    }

    @Test
    fun `navigation_generic — bare maneuver frame matches with NO flow (ambiguous branch)`() {
        val t = tree(node(id = "maneuverView"))
        assertEquals("navigation_generic", screen(t))
        assertNull("bare maneuver frame can't determine flow → must not assert idle", screenRuleset.matchFirst(t)?.flow)
    }

    @Test
    fun `navigation_generic — does not steal an offer popup (offer_popup wins)`() {
        // A real offer popup carries the DoorDash accept_button structure (not just the button
        // labels) AND a pay amount — the require demands the structure so our own overlay can't
        // masquerade as an offer (#4), the validate demands a parsed payAmount so a blank,
        // chrome-only frame isn't recognized as an offer (#498), and since #595 it must carry a
        // STORE leg (display_name) so the post-accept teardown frame can't re-mint a ghost.
        assertEquals(
            "offer_popup",
            screen(tree(node(text = "Decline"), node(text = "Accept"), node(id = "accept_button"), node(text = "$8.50"), node(id = "display_name", text = "Chipotle"), node(id = "maneuverView"))),
        )
    }

    @Test
    fun `offer_popup — teardown frame with no store leg is NOT an offer (#595)`() {
        // The post-accept transitional render: pay/distance/Accept/Decline chrome persist, the
        // store rows are gone — only the 'Customer dropoff' display_name leg remains (plus a raw
        // UUID in assignment_id_text). Re-parsing this as a new offer REPLACED the real accept
        // (ghost accept→timeout, 06-28 seq 141/142 + 06-30 seq 241/242). No store leg → UNKNOWN.
        assertNull(
            screen(
                tree(
                    node(text = "Decline"), node(text = "Accept"), node(id = "accept_button"),
                    node(id = "assignment_id_text", text = "0f487bb4-c8a8-46b1-8533-c2a0311f9133"),
                    node(text = "$26.75  Guaranteed (incl. tips)"), node(text = "7.6 mi"),
                    node(id = "display_name", text = "Customer dropoff"),
                    node(text = "Items can be added before checkout"),
                )
            ),
        )
    }

    // =========================================================================
    // Clicks — high-value action recognition
    // =========================================================================

    @Test
    fun `take_photo — capture_button (screen-agnostic)`() {
        assertEquals("take_photo", click(node(id = "capture_button")))
    }

    @Test
    fun `arrived_at_store — primary_action_button on pickup_pre_arrival (prism label via hasAnyText)`() {
        val n = node(id = "primary_action_button", children = listOf(node(text = "Arrived at store")))
        assertEquals("arrived_at_store", click(n, screenTarget = "pickup_pre_arrival"))
    }

    @Test
    fun `open_chat — chat_button_internal (screen-agnostic)`() {
        assertEquals("open_chat", click(node(id = "chat_button_internal")))
    }

    @Test
    fun `complete_delivery — on dropoff_navigation (distinct screenIs from existing rule)`() {
        assertEquals(
            "complete_delivery",
            click(node(id = "complete_delivery_steps_button"), screenTarget = "dropoff_navigation"),
        )
    }

    // #1668: the confirm sheet's End dash is the stepper's end-shift intent; the timeline's End dash,
    // which only opens that sheet, is not. Synthetic shape of the fielded click: a text-less button
    // whose title is a child `textView_prism_button_title`.
    private fun prismButton(title: String) = node(children = listOf(node(id = "textView_prism_button_title", text = title)))

    @Test
    fun `end_dash_confirm — the confirm tap carries the end-shift intent`() {
        assertEquals(
            SessionIntent.END_SHIFT_CONFIRM,
            click(prismButton("End dash"), screenTarget = "end_dash_confirm"),
        )
    }

    @Test
    fun `end_dash_confirm — Go back, or the actions container holding both buttons, is not the end`() {
        assertNull(click(prismButton("Go back"), screenTarget = "end_dash_confirm"))
        val container = node(id = "prism_sheet_actions_container", children = listOf(prismButton("End dash"), prismButton("Go back")))
        assertNull(click(container, screenTarget = "end_dash_confirm"))
    }

    // #1823: the Compose sheet's buttons are id-less clickable Views holding a text child.
    private fun composeButton(title: String) = node(children = listOf(node(text = title)))

    @Test
    fun `end_dash_confirm — Keep dashing on the Compose sheet is not the end`() {
        assertNotEquals(
            SessionIntent.END_SHIFT_CONFIRM,
            click(composeButton("Keep dashing"), screenTarget = "end_dash_confirm"),
        )
    }

    @Test
    fun `end_dash_confirm — a Compose container holding Keep dashing and End dash is refused`() {
        val container = node(children = listOf(composeButton("Keep dashing"), composeButton("End dash")))
        assertNull(click(container, screenTarget = "end_dash_confirm"))
    }

    @Test
    fun `end_dash — the timeline tap that opens the sheet does not carry the end-shift intent`() {
        val intent = click(node(text = "End dash"), screenTarget = "timeline")
        assertEquals("open_end_dash", intent)
        assertNotEquals(SessionIntent.END_SHIFT_CONFIRM, intent)
    }

    // #1697: Uber's GO OFFLINE tap is the stepper's go-offline end request. The tapped node is the generic
    // Carbon button, which also renders on the splash and active-trip windows, so only the online
    // "Finding trips" sheet may carry the intent.
    private val carbonButton = node(id = "carbon_action_button")

    @Test
    fun `go_offline — the Carbon button on the awaiting_offer sheet carries the go-offline intent`() {
        assertEquals(SessionIntent.GO_OFFLINE, click(carbonButton, screenTarget = "awaiting_offer"))
    }

    @Test
    fun `go_offline — the Carbon button on any other Uber surface is not a go-offline tap`() {
        for (target in listOf("active_trip", "splash", "idle_map", "home_dashboard", "offer", null)) {
            assertNotEquals("screenTarget=$target", SessionIntent.GO_OFFLINE, click(carbonButton, screenTarget = target))
        }
    }

    @Test
    fun `unrecognized click returns null`() {
        assertNull(click(node(id = "some_random_button")))
    }

    // =========================================================================
    // Helpers — minimal synthetic fixtures (no captured PII)
    // =========================================================================

    private fun raw(
        title: String? = null,
        text: String? = null,
        bigText: String? = null,
        channelId: String? = null,
        isOngoing: Boolean = false,
    ) = RawNotificationData(
        title = title,
        text = text,
        tickerText = null,
        bigText = bigText,
        packageName = "com.doordash.driverapp",
        postTime = 0L,
        isClearable = true,
        isOngoing = isOngoing,
        channelId = channelId,
    )

    /** A node carrying an id and/or text, with optional children. */
    private fun node(
        id: String? = null,
        text: String? = null,
        desc: String? = null,
        children: List<UiNode> = emptyList(),
    ) = UiNode(
        viewIdResourceName = id?.let { "com.doordash.driverapp:id/$it" },
        text = text,
        contentDescription = desc,
        children = children.toMutableList(),
    )

    /** A screen tree: a content root wrapping the given nodes. */
    private fun tree(vararg kids: UiNode): UiNode =
        node(id = "content", children = kids.toList()).also { it.restoreParents() }

    @Test
    fun `pickup_pre_arrival — prism-button path still matches`() {
        assertEquals(
            "pickup_pre_arrival",
            screen(tree(node(id = "user_name_label", text = "Pickup from"), node(id = "textView_prism_button_title", text = "Arrived at store"))),
        )
    }
}
