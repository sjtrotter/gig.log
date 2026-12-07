status: active
issues: #1239

- **An automatic confirm-decline tap is for the offer it was armed for (#1239):** only observable with Quick declines
  on and the `confirm_decline` capability allowed (the dev keeps it denied; with it denied the grant WARN fires first and
  this item cannot be seen).
  - Decline an offer and let the app confirm: the `Effects` INFO line reads `Performing confirm_decline on doordash for
    offer <hash> (instance …, evaluation …)` and the sheet closes.
  - No `Denied confirm_decline on doordash — not the live presented offer` WARN on a plain decline. One that does appear
    names its refusal (`OFFER_HASH`, `PRESENTATION_KEY`, `INSTANCE`, `NO_PRESENTED_OFFER`, `NO_BOUND_OFFER`): note what
    was on screen (a new card arriving behind the sheet is the expected case) in the session log. — Confirmed: 0/2
