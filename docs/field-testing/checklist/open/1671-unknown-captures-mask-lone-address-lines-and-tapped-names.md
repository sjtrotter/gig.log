status: active
issues: #1671, #1703

- **UNKNOWN debug captures mask an address on its own line and a tapped customer name (#1671, #1703).**
  Needs a dash with an accepted DoorDash offer (the frames caught right after Accept) and, for the Uber half, an Uber
  trip where you tap an order card, open Trip Details, or catch an offer card before Accept draws. Watch the pull's
  `UNKNOWN/` screen and click envelopes. How to tell it works: a house-number street line (the map pin's label over the
  offer card), a `<street>, <city>, <state>, USA` line and a `<street> & <street>, <city>` line read `[redacted]`; on a
  tapped order card, a first name and last initial in the button's own text or description reads `[redacted]` (a
  `For <customer> • <store>` line reads `For [redacted]`). Chrome such as `Decline`, `12 min (3.4 mi)`, `9 items` and
  `Shop & Deliver` stays readable; a masked store address, a count-led product line (`2 ct …`) or a `15 min Drive` ETA
  is expected. The UNKNOWN WARN `Capture backstop: UNKNOWN … (… addressBlock=<n> returnName=… tappedName=…)` carries
  only counts and flags. A readable customer street, cross-street or tapped customer name in an UNKNOWN envelope is the
  thing to report.
  - Issues: #1671, #1703. Confirmed: 0/2 (awaiting field validation)
