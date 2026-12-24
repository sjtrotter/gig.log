status: active
issues: #1320

- **A recognized capture masks an overlay's customer slots even when another screen's rule wins the frame (#1320).**
  Needs a dash with a drop-off where you open Help or an issue sheet over the drop-off card (any `For <customer> •
  <store>` header), or the "Can't hand order to customer" page. Watch the pull's recognized envelopes under
  `dropoff_pre_arrival/` and the other drop-off folders, and the click envelopes whose `screenTarget` is one of them.
  How to tell it works: a `For …` line reads `For [redacted]` or `For [redacted:<4hex>]`, a `Contact <name>` title reads
  `Contact [redacted…]`, and nodes under `customer_name`, `order_cx_name`, `tvTitle`, `tvLastMessage`, `message_input`
  and the other customer view ids read `[redacted…]` in every field; `Contact support` stays readable. The frames keep
  their usual folders (no new `UNKNOWN/` files from this). The app log's `PipelineStats` summary carries
  `recognizedBeltScrubs=<n>` once the second pass has masked anything, and a WARN `Capture backstop: recognized …
  (reasons=… ruleId=…)` names only reason words and the rule. A readable customer name, `For` line or address line
  in a recognized envelope is the thing to report; store names masked under `user_name` on pickup screens are
  expected.
  - Issue: #1320. Confirmed: 0/2 (awaiting field validation)
  - desk 12-24 (pull of 12-08 to 12-24, build `8a3296de`): no readable `For <name>` line in any recognized envelope; 14 recognized issue-sheet envelopes read `For [redacted…]` under their own rules. The combined-frame case (an overlay under another screen's rule) was not clearly exercised: the belt's 297 WARNs (and 36 DEBUG lines) are mostly on offer cards (146) and Instacart's online screen (145); the other six are on `shopping_item`, `delivery_summary_expanded` and `dropoff_multi_order_confirm` (#1818). Counter unchanged.
