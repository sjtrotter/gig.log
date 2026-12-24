status: active
issues: #1493

- **The per-offer crediting shadow logs its lines (#1493).** Desk only; nothing on screen changes. In a pull with a
  stacked or add-on job, grep the DEBUG log for `#1493 shadow` (tag `StateMachine`). Three kinds of line:
  - `link:` at each drop's retire (`via=retire`) or when the next drop's screen displaces it (`via=displaced`):
    `proven=true offer=<8 chars>`, or `proven=false reason=<gate>` with `(would wait for whole job)`. A same-store
    stack reads `SAME_STORE`; a drop whose customer no pickup recorded reads `HINT_ONLY` or `NO_PICKUP_MATCH`; an
    add-on whose drop count is unknown reads `UNKNOWN_DROP_COUNT`.
  - `credit:` when a retire completes every drop of a proven offer: `kind=` (`ADD_ON`, `SINGLE_DROP_ORIGINAL`,
    `STACKED_ORIGINAL`), `amount=` in cents, and `variantA=`/`variantB=`. A stacked original reads both false.
  - `write:` at each delivery row the app writes (`site=close` or `site=exit`): the `offerShare=`, `arm=`,
    `paidFrom=` and `receipt=` that row carries. The first `write:` line per drop is the one in the log.

  How to tell it works: each delivered drop has a `link:` line; each proven offer has at most one `credit:` line; an
  add-on whose own store had one pickup
  shows `proven=true` and one `credit:` line at its drop's retire, before the job's `write:` lines; per offer, the
  `credit:` amount and the `write:` shares of its drops can be set side by side, with the time between them. Lines
  carry ids, 8-character offer-hash prefixes, cents and flags only, never a store name or a customer hash. Report the
  counts per variant so the developer can decide whether to turn per-offer crediting on.
  - Issue: #1493. Confirmed: 0/2 (awaiting field validation)
  - desk 12-24 (pull of 12-08 to 12-24, build `8a3296de`): 22 `link:`, 7 `credit:` and 29 `write:` lines for 29 delivered drops, so 7 drops have no `link:` line (the first is 12-16 19:00:13; `write:` lines start 12-13). Job 299 (12-21) shows the shadow's value: it credited offer `16adcc0e` (1050¢, `SINGLE_DROP_ORIGINAL`) to drop 303 alone and left the add-on's drop 300 `NO_OFFER_AT_STORE`, where the live rows split $10.50 over both. Counter unchanged.
