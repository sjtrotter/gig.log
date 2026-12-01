status: active
issues: #1076, #1083

- **🆕 NEW — #1076 — force-stop / restart with an offer card up: no phantom accept; the card times out
  or is re-armed.** An offer card on screen at a crash used to be restored with no expiry timer, so a
  tap after the restart could latch onto it and the next task screen recorded it accepted at any store.
  Recovery now pools a card already past its expiry (120 s, or the card's own countdown) as an expiry,
  and re-arms the expiry of a card still inside it. **On a dash:** with a card up, force-stop gig.log
  and relaunch it. (a) Relaunch after the card's countdown has run out, then take different work:
  that offer must not show as accepted; it links only to work at its own store, else it ends not taken
  at the shift end. (b) Relaunch within the countdown and let it lapse: the card's heads-up clears
  and the offer ends like any expired one. **Desk, after the pull:** `grep "Recovery: offer"` shows one
  INFO line per card timed out at the restart (hash only); `grep "Recovery re-armed"` counts the re-armed
  timers; each offer instance has exactly one outcome row in `app_events`.
  Confirmed: 0/2
