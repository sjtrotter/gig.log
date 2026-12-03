status: active
issues: #1097

- **One automatic confirm-decline tap per decline (#1097):** decline an offer and confirm on DoorDash's "sure you
  want to decline" sheet. The app arms at most one automatic confirm tap each time the sheet opens.
  - With the `confirm_decline` capability left denied (the dev's standing choice): one
    `Denied confirm_decline — no granted capability for rule …` WARN (tag `Effects`) per decline, not two. The
    2026-09-08 dash logged 28 for 14 declines.
  - Cancel the sheet back to the card and decline again: the reopened sheet logs its own one WARN.
  - A second offer declined later in the shift logs its own one WARN. — Confirmed: 0/2
