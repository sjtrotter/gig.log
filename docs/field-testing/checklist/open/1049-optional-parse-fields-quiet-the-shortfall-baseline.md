status: active
issues: #1049

- **Optional parse fields leave the parse-shortfall census without a skip-list (#1049).**
  Dash a normal shift on DoorDash with some waiting for offers (the "Finding offers" screen, its loading variant and
  the card-less render), a drive along the way to a zone and a look at the main map. Watch: the INFO `PipelineStats`
  summary's `parseShortfall{…}` suffix and the `ParseHealth` WARNs. How to tell it works: no `parseShortfall` entry for
  `doordash.screen.waiting_for_offer`, `doordash.screen.dash_along_the_way` or `doordash.screen.idle_map` (before
  this change `waiting_for_offer` led the census, 180 on 2026-09-15). Every entry that remains is read as a defect,
  with no rule skipped; `doordash.screen.set_dash_end_time` on an empty starting point and
  `doordash.screen.pickup_shopping` before its counts draw still report, on purpose. A `bindShortfall{…}` entry is a
  separate signal and is unchanged.
  - Issue: #1049. Confirmed: 1/2
  - desk 12-24 (pull of 12-08 to 12-24, build `8a3296de`, DoorDash 8.111.12 and 8.112.10): no `parseShortfall` entry for `waiting_for_offer` (364 frames), `dash_along_the_way` (14) or `idle_map` (74 DoorDash frames). The only entry in the pull is `doordash.screen.pickup_shopping=1`, which reports on purpose. Two ParseHealth WARNs in 11 days (`delivery_summary_collapsed` `expandButton`, 12-16 19:07:32; `pickup_shopping`, 12-21 11:56:44). Confirmed from the logs at the developer's instruction (2026-12-24).
