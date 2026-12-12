## 2026-12-04 (desk analysis of the 12-04 pull: four Instacart batches viewed during a DoorDash shift, totals, miles and items read right, none taken; the first batch-list frames for #1717; every Instacart offer is stored as "Unknown Store"; a two-order batch is stored as one order)

- **Date:** 2026-12-04 (shift), pulled 2026-12-04.
- **Platform(s) tested:** Instacart Shopper (debug build) online beside a DoorDash shift. This log covers the Instacart side only; the DoorDash shift was not analyzed.
- **Branch under test:** `0.233.1+af6733a8` (master after the #1351 merge, installed 06:49 from the master CI APK by `adb install -r`; first startup in the log 06:49:31), on every `PipelineStats` line of the shift. Everything merged on 12-03 is on the phone, including #1730 (Instacart order-screen privacy) and the whole-dollar half of #1732.
- **Field conditions:**
  - Instacart online 07:35:37 to 09:36:32 (offline home), shift end committed 09:36:42.
  - Four batches offered, all opened from the list, none accepted. The dasher was on a DoorDash pickup at the time of the first one and switched between the two apps.
  - No accepted batch, so the #1730 order screens and #1731's order steps were not exercised.

### Working as intended

1. **Four batches, four offers, totals and miles read correctly.** Every batch's total, miles and item count matched Instacart's own card (the order count did not, finding 5):

   | Opened | Total | Miles | Items | Orders on the card | `orderCount` stored |
   |---|---|---|---|---|---|
   | 07:46:21 | $9.09 | 1.6 | 9 | 1 | 1 |
   | 07:48:46 | $8.89 | 0.5 | 2 | 1 | 1 |
   | 07:52:32 | $14.66 | 7.5 | 15 | 2 | 1 |
   | 08:11:19 | $10.73 | 6.2 | 15 | 2 | 1 |

   The "$N batch earnings + $N tip" line under each total was never read as pay. Each offer got one card (`offer posted`) and one heads-up. At shift end all four ended `OFFER_NOT_TAKEN` (`#1119 shift end: 4 offer(s) not taken, 0 tied`), which matches what happened.
2. **A batch re-opened within its two minutes joined its first visit.** The $9.09 batch was opened at 07:46:21, the dasher switched to DoorDash (pickup screens 07:46:36 to 07:46:40), and opened the same batch again at 07:46:53. Its offer was still pending (it pooled at 07:48:21), and the second visit produced no second offer: one `offer_records` row, one card.
3. **The "Offline — Unable to look for batches" eyebrow never ended the shift.** It is present in the tree of almost every online frame of the shift (list, recommended stores, "Looking for a batch"); the shift ran unbroken from the online screen to the offline home.
4. **Start and end came from the screens, not the tap.** The `go_online` click at 07:35:36 started nothing; the online screen at 07:35:37 started the shift. The offline home at 09:36:32 ended it after the 10 s grace.
5. **No customer data in the Instacart captures.** No accepted batch means no customer screen was seen; the 50 Instacart captures dated 2026-12-04 (40 of them inside the shift) hold store names, store addresses with distances, batch totals and the dasher's first name (in Instacart's own pushes). Customer-shape sweeps (`For <Name> <I>.`, `Customer Notes`, `Deliver to`, `Pickup for`) found nothing.

### Findings

1. **The batch list is captured for the first time (#1717).** The list screen ("N available batches", one card per batch with the total, order type, items, points, store, store address and miles) went UNKNOWN as expected and was captured:
   - a list with one batch (07:46:17, 07:52:30, 08:11:16),
   - a list with two batches from two stores (07:48:41: the CVS batch above the H-E-B one),
   - a batch leaving the list without being taken: the $9.09 batch is on the 07:48:57 list and gone by 07:51:53, when the list shows only recommended stores.
   Still missing for #1717: a list frame around an accepted batch.
2. **Each offer stayed pending until 120 s after it opened, although the dasher went back to the list well before that.** Observed: every offer left only when its `OFFER_EXPIRY` timer fired (`pooled via EXPIRY_TIMER`, 120 s after it opened), although the list was on screen within seconds (07:47:06 for the first batch).
   - Likely cause: the list screen is UNKNOWN, and UNKNOWN frames never reach the state machine, so nothing tells it the batch sheet closed.
   - If so, a re-open inside those two minutes joins (item 2 above), and a re-open after them would mint a second offer, the open half of #1732. This pull did not exercise the late re-open, so that half is a prediction, not an observation.
   - One possibility to explore with #1717's design: a recognized list frame could tell the state machine the sheet has closed.
3. **Every Instacart offer is stored with merchant "Unknown Store".** The batch card carries no store name in its text; the store appears only in the map marker's description (masked in the capture) and on the list card. Instacart's push for each batch names the store and the total ("new $9.09 batch available", "It's from H-E-B."); all four batch pushes of the shift went UNKNOWN.
   - Hypothesis: the push, or the list card, could supply the offer's store, which #1729 needs to measure the drive to the store. A push that fills in an offer touches the push-neutrality rule (CLAUDE.md §3), the same question #1724 asks for Uber's "Going to <store>" push.
4. **A re-open inside the window did not re-present the offer.** The 07:46:53 visit produced no new card or heads-up. #1732's proposal says the dasher gets the card and the voice on every visit. A prediction from the code, not observed here: a re-open after the window mints a new offer and so does get a card.

5. **A "2 Shop & deliver" batch is stored as one order.** Both two-order batches (07:52 and 08:11) have `orderCount` 1 (`orderCountProven` 0) in `offer_records`; the card reads "2 Shop & deliver · 15 items". The rule comment in `matchers/rules-unbound/instacart.json5` maps one order per type row, and a two-order batch draws one row with a leading 2, so the count of orders may never be read from that number. The 15 items are stored on the one order.
   - The time estimate is probably not affected by the count itself: the evaluator works from the total items plus the legs, and two orders with the same 15 items would give the same figure. A separate question is whether a second drop-off adds time the estimate leaves out; that would need the evaluator's handling of a multi-order shop offer.

### Open questions

1. Should a re-open inside the two-minute window present the card again, as #1732 proposes for a rejoin from the pool?
2. Is the batch list (rather than the batch sheet) the better place to read an Instacart offer, given it names the store and every listed batch at once? That is #1717's design question.

### Verification TODOs

- An accepted Instacart batch: the list frame around the accept (#1717), the order steps (#1731), and the order-screen masking (#1730).
- A batch re-opened more than two minutes after its first visit (#1732).
- A whole-dollar batch total (#1732's `$15` case): none of the four totals here was whole-dollar.
