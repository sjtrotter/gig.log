status: active
issues: #1606, #1119

- **A tied job is answered with its offer (#1606):** after a shift where work at a store tied two or more waiting
  offers, the shift page shows "1 job could be from N offers" with a Choose button. Choose opens "Which offer was
  this delivery from?" listing each offer (time, store, Not taken or Declined, offered pay, miles), most recent first,
  none selected; Confirm stays disabled until one is picked, and the picked offer shows "Delivery pay $A to $B" (or
  "Delivery pay $A, no change" when the job already has receipt pay). Confirm: the line goes, the job's card holds
  the chosen offer, and a job with no pay shows its deliveries as "Offer amount, est.". Not sure, Back or a swipe
  saves nothing and the line stays. "Undo offer choice" on the job's sheet brings the line back and removes the
  estimate. Broken = a save without Confirm, a receipt-paid or edited delivery re-priced, or the line staying after
  Confirm.
  — Confirmed: 0/2
