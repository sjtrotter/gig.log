## 2026-12-24 (desk analysis of the 12-24 pull: DoorDash shifts 12-13 to 12-23 beside Instacart and Uber; DoorDash's End dash sheet moved to Compose and two dashes merged; two add-ons recorded as not taken; two drops with no arrival; Instacart's status banners went unrecognized; DoorDash short $11.40)

- **Date:** 2026-12-13 to 2026-12-23 (shifts), pulled 2026-12-24.
- **Platform(s) tested:** DoorDash, with Instacart Shopper (debug build) online beside it most days and Uber on 12-17 and 12-21.
- **Branch under test:** `0.233.1+8a3296de` from 12-12 07:07:30 on every `PipelineStats` line; every shift ran on it. From 12-08 09:34 to 12-12 07:07 the phone ran `0.233.1+d0281b2c` and no shift ran. Not on the phone: #1822, #1824 (EIA refusal fixes) and #1825 (the Compose End dash sheet rule). Master at the time of this log: `d662014a3`. Platform apps: DoorDash 8.111.12, then 8.112.10 from 12-19; Instacart 4.508.13-p then 4.509.6-p; Uber 4.609.10002 then 4.610.10001. The DEBUG log starts 12-11 00:32; 12-08 to 12-11 is INFO only, and no shift falls in that gap.
- **Field conditions:**

  | Day | DoorDash shifts | DoorDash total | App total | Instacart | Uber |
  |---|---|---|---|---|---|
  | 12-13 | 2 | $28.15 | $28.15 | — | — |
  | 12-16 | 5 | $48.55 | $41.96 | 1 shift, 6.0 h, 17 offers | — |
  | 12-17 | 1 (262, two dashes merged) | $61.30 | $61.30 (+$2.00 cash tip) | 1 shift, 1.1 h, 27 offers | 1 shift, 4 min, 1 offer |
  | 12-20 | 1 | $37.95 | $37.95 | 1 shift, 2.4 h, 11 offers | — |
  | 12-21 | 8 (5 earned nothing) | $38.45 | $34.20 | 1 shift, 9.7 h, 42 offers | 2 shifts, 21 offers |
  | 12-22 | 6 | $113.51 | $112.95 | 1 shift, 8.0 h, 25 offers | — |
  | 12-23 | 1 (earned nothing) | — | — | — | — |

  - DoorDash: $327.91 reported over 24 shifts, $316.51 recorded, $11.40 short. No Instacart batch and no Uber trip was accepted, so the Instacart and Uber order flows (#1731, #1724 to #1726) were not exercised.
  - DoorDash showed an updated Independent Contractor Agreement ("Last Updated: November 16, 2026", agree or disagree) on 12-13 at 11:27 (UNKNOWN captures `2026-12-13_11-27-45-974__…__d5f9b6__e343cf56.json` and the frames after it).

### Bugs

1. **DoorDash rebuilt its End dash confirm sheet, and two dashes merged into one shift.**
   - Between 12-13 14:05 and 12-16 11:37, on the same DoorDash build 8.111.12, the sheet moved from a View-based sheet to a Jetpack Compose one, with a new title ("Are you sure you want to end your dash?"). `doordash.screen.end_dash_confirm` stopped matching (the census `silent_rule_death` alarm), and none of the 34 Compose sheet windows in the pull (31 of them this sheet, 3 other sheets) produced a click event. Likely consequence: the End dash tap no longer arms the shift's end.
   - 12-17: a dash ended at about 16:09:23, the dasher went to Uber before DoorDash drew a recognizable offline home, and shift 262 ran on to the next dash's summary at 19:15:23: 189 minutes against DoorDash's 145, and 10 offers against DoorDash's 7. Earnings and miles are right.
   - Other zero-earning shifts ended at the offline home 2.8 to 24.9 s after the tap; earning shifts ended at the dash summary about 2.5 s after it.
   - Likely cause (the repo's own finding for the Compose offer card, #1104/#1114): a Compose sheet sends no click event for a human tap.
   - **Status:** Partially closed — the screen rule shipped in #1825 (2026-12-24, closes #1823; not on the phone during these shifts). Open: the lost End dash tap and the merged shift (#1140). Full analysis: `~/dashbuddy/design/2026-12-24-rule-death/analysis.md`.
2. **Two accepted add-ons joined a running job and ended "not taken" ($10.59 of the $11.40).**
   - Shift 247 (12-16): add-on `d0bd52e1` (+$8.25) at the Pizza Hut already in job 253. New pickup and drop tasks appeared inside the job; every frame logged `#1119 no pooled offer at this store`. Both drops were priced from the first offer ($6.59). DoorDash's summary reads "Offers accepted 4 out of 6"; the app has 3 and one `OFFER_NOT_TAKEN` (seq 7630).
   - Shift 298 (12-21): add-on `7374c922` (+$4.00) at a second store, Urban Bird Hot Chicken, inside job 299. The card's merchant line names both stores. `OFFER_NOT_TAKEN` seq 8079. The #1493 shadow credited the right offer to the right drop.
   - The dasher's receipt match on 12-17 (`RECEIPT_MATCHED` seq 7777) spread the add-on's $8.25 receipt over both drops of job 253. Likely cause (code read, untested): the match suggestion ticks every drop of a job whose rows carry one offer.
   - Likely cause: nothing searches the offer pool when new work appears inside a running job. A second possibility for shift 298: the card's two-store merchant line would not match one store's key even if the search ran.
   - **Status:** Open (#1600). Evidence added to #1600.
3. **A pickup was confirmed under a static add-on card.** 12-16 19:13:31 the add-on card of bug 2 covered the Pizza Hut pickup screen (arrived 19:11:03). One card frame reached the state machine; the leave timer fired at 19:13:41.455 and confirmed pickup 255 (seq 7600) while the dasher was still at the counter; a second pickup named "Unknown" started at 19:13:46 (`Pickup: Unknown` chat line). Two other add-on cards (12-21 18:32:46 at a pickup, 19:37:06 on the way to one) committed nothing when the timer fired.
   - Likely cause (the #1816 hypothesis): identical card frames are dropped before the state machine, so a card that does not change pushes the timer back once.
   - **Status:** Open (#1816). Evidence added to #1816.
4. **Two shop pay adjustments never reached the records ($0.81).** Shift 307 (Target, sheet 12-21 19:42:02) and shift 330 (H-E-B, sheets 12-22 15:06:49 and 15:06:50): `shopping_pay_adjustment` was recognized, DoorDash drew no receipt after the drop, and the rows kept the offer's pay: $0.25 and $0.56 short.
   - Likely cause: the sheet's rule is recognize-only by design (it states no amount), and without a receipt nothing carries the raised pay.
   - **Status:** Open (#550). Evidence added to #550.
5. **Two leave-at-door drops have no arrival.** Drop 309 (12-21 Target shop) and drop 276 (12-17, job 275) were finished through DoorDash's "Drop off steps" page: "Complete delivery steps" tap, the page (`dropoff_step_instructions`, recognize-only), the camera, the photo. No arrived-phase screen was recognized, so `arrivedAt` is null, `milesToDropoff` is null and `milesBasis` is `LEGACY_SPAN`. Drop 309 closed on the leave timer after the offers home appeared; drop 276 was confirmed when the next drop's card appeared. These are the pull's only two `dropoff_step_instructions` matches and its only two drops without an arrival (27 of 29 drops from 12-13 on have one).
   - Likely cause: the "Drop off steps" page hosts the photo step itself, and its rule declares no phase. The rule's own comment leaves "should it carry `task:dropoff:arrived`" open.
   - The drop card for 309 also fell to UNKNOWN on three mid-render frames (20:08:24, 20:08:28, 20:09:05.553: the header and "Delivery for" only, or the card without its "Complete delivery steps" button). Its complete frames were recognized as `dropoff_pre_arrival`, which declares the navigation phase, so these UNKNOWN frames are probably not the cause.
   - **Status:** Open (#1828).
6. **A two-store shop's second customer has no store.** Job 275 ("Walgreens & Sushi Seven", 12-17, `orderCount` 2): drop 276 has `storeName` null, `D6 join miss … matched 0 of 1 pickup-lineage customer hashes across 2 stores` at 19:01:39, and the #1601 settlement refused with `STORE_MISSING`. Pay was right ($8.28 + $8.27 = the $16.55 receipt).
   - Likely cause: the pickup lineage carries one customer hash for a job with two customers, as in the 12-07 case on #1771. The order count was right here, so it is not the count alone.
   - **Status:** Open (#1771). Evidence added to #1771.
7. **Instacart's status banners leave the online screen unrecognized and set off a false recognition notice.** "Offline — Unable to look for batches" (12-21 11:07 to 11:10, 7 layouts; 12-22 11:30 to 14:09, 42 layouts) and "Difficulty looking for batches" (12-17 15:44 to 15:45, 3 layouts) replace "Looking for batches...". `instacart.screen.online` rejects the first and has no anchor for the second, so the frames are UNKNOWN; the shift stayed open, as the rule intends. On 12-22 at 14:09:17 `RecognitionHealth` logged "80% of the last 50 instacart frames classified UNKNOWN" and posted a recognition notice to the phone. Between 11:30 and 14:09 that day Instacart still offered 13 batch sheets, all recognized.
   - Likely cause of the notice: the banner frames count as UNKNOWN for the health check. What Instacart means by "Offline" while it still offers batches is not known; one possibility is a connection or batch-search notice.
   - **Status:** Open (#1829).
8. **Instacart offers: re-opens, order counts and stores, again.**
   - 122 Instacart offer rows for 105 distinct hashes; 13 batches recorded two to four times (`9f93f56c` four times on 12-17 15:46 to 15:54; `e8681932` at 12-20 19:01:26 and 19:10:24). Within one hash the stored miles change between visits. Likely cause: the drive to the store is measured again each visit (`StoreLeg` lines). **Status:** Open (#1732). Evidence added.
   - Batch `b47f40e5` ("2 Shop & deliver", 15 items, $19.30, 12-22 11:47:30) stored with `orderCount` 1. **Status:** Open (#1771). Evidence added.
   - All 122 rows have `merchantName = 'Unknown Store'`. Of 46 `StoreLeg` `NO_MATCH` lines, 25 found one place with the right house number and a street name that did not match. **Status:** Open (#1774). Evidence added.
9. **Uber's "I'm interested" card is unrecognized, and none of its offers was recorded.** 12 layouts (12-17 16:10:33 to 16:11:04; 12-21 12:57:08, 17:42:03, 17:42:12, 17:46:01) of a single offer card with the button "I'm interested" instead of "Accept" or "Match"; `uber.screen.offer` requires one of those two, so the frames and a tap on one (12-21 12:57:12) are UNKNOWN. One frame reads "Another driver matched to this request". **Status:** Open (#251). Evidence added to #251.
10. **Privacy: a customer's first name and last initial saved unmasked on an unrecognized DoorDash help page.** "Order has long wait time" (12-21 11:17:45, after `pickup_resolution_options`): a `For <first name> <last initial>. • <store>` line in UNKNOWN capture `2026-12-21_11-17-45-961__…__deb24b__05b52545.json`. The same page is row 1 of #1309's slice 2 (10-09, then rendered without "For "). The only hit for that shape in the pull.
    - Likely cause: the unrecognized-screen backstops have no `For <First> <I.>` shape.
    - **Status:** Open (#1827, #1309). Evidence added to #1309. Purge the capture once #1827 has its fixture; check the census server for a stored copy.
11. **The recognized-frame privacy belt warns on Instacart's online screen.** 145 `WARN Capture backstop: recognized … reasons=venue ruleId=instacart.screen.online` lines, next to 146 on DoorDash offer cards. On the online screen it masks one store's name and address in the recommended-store list and leaves the others raw. **Status:** Open (#1818). Evidence added.
12. **The census still refuses all Instacart data.** `healthSkippedBadVersion` reached 698; `census batch rejected reasons={bad_version=49}` on 12-24; the server ledger shows 57 `bad_version`, and `/ops/health` has no Instacart row. **Status:** Open (#1728); its privacy hold (#1730) is closed. Evidence added.
13. **The open DoorDash side menu was captured as UNKNOWN once.** `UNKNOWN/2026-12-13_14-02-55-754__…__b90a25__502ea807.json` is the open menu (full item list, `side_nav_compose_view`), but its `side_nav_content_container` is not clickable, the open-drawer signal the rule requires. It came 1 s after a `LauncherActivity` relaunch (14:02:54.699). The three `side_nav_drawer` captures (12-09, 12-13 14:02:44, 12-22) all show the menu open with a clickable container. This is the "Broken" case named by the #1342 checklist item. One possibility: the menu redrew during the relaunch before its scrim. **Status:** #1342 closed; checklist evidence only.

### Working as intended

- **#1058 must-watch, both leaks:** the alcohol arrival card (12-17 18:08:17, 18:12:02, 18:13:23) was recognized as `dropoff_pre_arrival` with the name and street hashed and line 2 and the instruction body plain `[redacted]`. `target=dropoff_workflow_sheet` 3 times (12-17 17:54:25, 18:35:45; 12-22 17:44:55), every envelope masked. Check 1: 6 UNKNOWN hits, none with customer text.
- **#919:** 11 of the 13 `chat_conversation` envelopes carry the compose box, and its `message_input` reads `[redacted]` in every one.
- **#1672:** 16 receipts, 16 `Performing expand_earnings`, 3 `#1672 receipt already expanded … dropped`.
- **#1458 (data half):** six two-drop jobs (248, 253, 258, 275, 299, 322) committed both rows at the last drop's close; no `#1458 job … left open` line.
- **#1601:** `settled r1` for jobs 248 ($17.90), 258 ($15.81) and 322 ($25.80); job 275 `not settled: STORE_MISSING` (bug 6).
- **#1493:** shift 298's shadow lines credit the right offer to the right drop.
- **#917:** 64 `Odometer start` / `Odometer end` lines across the shift days, no `tracking=0 expected=1` line; the desk analysis found log miles equal to the odometer span on every shift.
- **#1097:** 118 `Skipped confirm_decline` lines; the capability stays off by the developer's choice.
- **#1729:** 126 `StoreLeg` lines: `LEG` 33, `CACHED` 40, `NO_MATCH` 46, `LATE_ADDRESS` 4, `NO_ADDRESS` 3.
- **#1722:** `UNKNOWN diagnostic cap (200) reached` on 12-17 19:14:57 and 12-21 19:01:02; captures to disk continued.
- **Uber GO OFFLINE** (`uber.click.go_offline`) still armed the graced end (12-17 16:13:57, 12-21 12:58:10).
- **Money:** 8 of 12 earning DoorDash shifts match DoorDash to the cent; the other four are bugs 2 and 4. Drop miles stay at or under the odometer span on every shift.
- **ERROR lines:** none in `shareable.log`.

### Field UX context

- The End dash sheet is up 0.6 to 1.5 s when the dasher ends; 8 of 31 openings were dismissed and reopened within about 20 s.
- DoorDash's offline home took up to 22 s to draw on 8.112.10 (12-21 18:20:43 to 18:21:05).
- Instacart stayed online for most of each DoorDash day (6.0 h, 9.7 h, 8.0 h shifts), and its status banners appeared during DoorDash shifts 287 and 312.
- The dasher opened Uber's Discover and Reservations pages on 12-22; scheduled offers with pay and times are listed there, unrecognized.

### Privacy sweep (new captures)

- One raw customer name: bug 10. No phone number, gate code, PIN, coordinates or map URL in captures or `shareable.log`.
- No dasher banking text in any capture. The sensitive-marker drops (`Tr12`, `sh30`, `Cr7`) wrote no file.
- `shareable.log`: no customer name or street shape; Chat and Tts INFO lines carry lengths only.
- Not for fixtures: the shop drop-off and shopping-list captures with item lists (for example the 12-21 20:08 to 20:09 drop card frames), and Instacart online captures with store addresses until they are checked.

### Open questions

1. Should DoorDash's "Drop off steps" page mark the arrival (bug 5), given it opens from the "Complete delivery steps" tap in both sightings?
2. Should an Instacart frame with an "Offline — Unable to look for batches" banner count as online evidence, or claim no mode as the rule comment says (bug 7)?
3. Is Uber's "I'm interested" button an accept, a request to be matched, or neither (bug 9)? Nothing after a tap on it was captured.
4. DoorDash's updated Independent Contractor Agreement (November 16, 2026): does `LEGAL.md`'s reading of §15.4 still hold against the new text?

### Verification TODOs

- A DoorDash shift end on a build with #1825: `target=end_dash_confirm` within a second of the Compose sheet's window.
- An add-on accepted inside a running job, after any #1600 change: the add-on links, and a receipt match on that job suggests the add-on's drop alone.
- A second "Drop off steps" drop, to see whether the page can render before the door.
- An Instacart batch accepted with capture on (#1731), and the list frame around it (#1717).
- An Uber "I'm interested" press followed to its outcome.
