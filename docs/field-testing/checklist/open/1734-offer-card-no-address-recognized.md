status: active
issues: #1734

- **#1734 an offer card with no store address line is recognized:** DoorDash sometimes draws an offer card whose store line has no address under it (store name, then `Customer dropoff`). Working = the card gets the offer card and voice, the pull shows the frames under `captures/doordash/accessibility.window/offer_popup/` with an `OFFER_RECEIVED` carrying its pay and miles, and the offer lands in the shift's offers. Broken = the card's frames under `UNKNOWN`, or no offer record for a card you saw. Also watch: a screen that is not an offer card (the drawer, a pickup or dropoff sheet) never shows the offer card. — Confirmed: 0/2
