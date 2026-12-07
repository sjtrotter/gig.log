status: active
issues: #1490

- **A drop that showed a receipt with no pay in the middle of a stack is priced when the job closes (#1490):**
  on a receipt-less stacked job (a shop order, or any job whose drops show no pay), when a drop's delivery
  summary appears with no money on it while another drop is still to go, that drop records no pay at first.
  When the last drop finishes and the job closes, the shift's recorded pay rises by the whole quote, not by the
  last drop's share alone: a $12 two-drop job ends at $6 + $6 on the shift page, both drops reading as an
  offer estimate.
  - The pull's DEBUG log has one `#1490 close attribution: job …` line (tag `StateMachine`) at the close, and
    a `JOB_OFFER_PAY_ATTRIBUTED job …: 1 of 2 drop(s) filled` line (tag `Projector`). A `refused:` WARN
    names why the job kept what it recorded (receipt pay, the dasher's pay, a match, or the quote ceiling).
  - A drop the dasher already edited (pay, tip or miles) keeps the dasher's figures. — Confirmed: 0/2
