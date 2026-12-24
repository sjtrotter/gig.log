status: active
issues: #1722

- **UNKNOWN captures: one platform's flood never stops another platform's new screens from saving; the log names skipped layouts (debug build, #1722).**
  Dash with two platforms on, ideally one of them busy with new screens (onboarding, an order's steps). Watch, in the
  pull: each platform's `captures/<platform>/accessibility.window/UNKNOWN/` folder keeps gaining files while the other
  platform is busy, including after `app.log` shows `UNKNOWN diagnostic cap (200) reached`. When a platform reaches its
  own limit, `app.log` carries one WARN `UNKNOWN capture cap (300) reached for <platform>` for that burst, then DEBUG
  `UNKNOWN capture skipped (cap): platform=<platform> layout=<hex>` lines, and a DEBUG `UNKNOWN capture cap re-armed`
  line after 30 quiet minutes on that platform. How to tell it works: no platform's UNKNOWN folder goes silent for
  hours while that platform shows new screens; the `PipelineStats` summary carries `unknownCaptureSkipped{dup=…,cap=…}`;
  no two capture files share a name (names end in an 8-character capture id); census, health and shadow counts look
  like earlier dashes.
  - Issue: #1722. Confirmed: 1/2
  - desk 12-24 (pull of 12-08 to 12-24, build `8a3296de`, DoorDash, Instacart and Uber): `UNKNOWN diagnostic cap (200) reached` on 12-17 19:14:57 and 12-21 19:01:02, and UNKNOWN captures kept saving afterwards (DoorDash 11 and 36 more those evenings, Instacart 3 after the 12-21 one). `PipelineStats` carries `unknownCaptureSkipped{dup=2420,cap=0}`; no two of the 2,595 capture files share a name. No platform reached its own 300 limit, so the `skipped (cap)` and `re-armed` lines were not exercised. Confirmed from the logs at the developer's instruction (2026-12-24).
