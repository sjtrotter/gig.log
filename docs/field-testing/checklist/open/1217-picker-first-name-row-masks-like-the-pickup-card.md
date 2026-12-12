status: active
issues: #1217

- **The order picker's first-name-only row masks with the pickup card's hex (#1217).**
  Needs a stacked pickup where DoorDash shows the "Select an Order" picker and one order's row reads
  `For <first name> by <time>` (no last initial). Watch the pull's `pickup_order_picker` envelope and that customer's
  pickup card envelope (`pickup_arrival`). How to tell it works: the row masks to `For [redacted:xxxx]` and its four
  hex equal the pickup card's `customer_name` mask for the same customer; a row with a last initial still matches its
  card as before. The due time never shows in the envelope. A raw name or time, or a row landing in `UNKNOWN/`, is the
  thing to report.
  - Issue: #1217. Confirmed: 0/2 (awaiting field validation)
