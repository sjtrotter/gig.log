status: active
issues: #1398

- **A decline confirmed more than 15 s after the confirm sheet appeared is recorded as a decline (#1398):** on a DoorDash offer, tap Decline (on the card or the heads-up), then leave the "Decline offer" sheet up for 20 s or more without touching it (read it, or try its pause-offers-from-this-store switch), then confirm with time still on the countdown. On another offer, open the sheet, go back to the card, and let the countdown run out. Working = the slow decline ends the shift `OFFER_DECLINED` with `declineEvidence` `SHEET_WINDOW` (the ended shift page shows it declined, not "Not taken"); the cancelled sheet ends `OFFER_NOT_TAKEN`. Desk: the DEBUG line `pooled via FRAME … demoted by the decline sheet` at the slow decline's leave, and `card back after the decline sheet` for the cancelled one. Broken = the slow decline ends `OFFER_NOT_TAKEN`, or the cancelled sheet ends `OFFER_DECLINED`.
  - Confirmed: 0/2
