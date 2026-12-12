status: active
issues: #1482

- **Cash tip amount buttons always add, and the log's gas row shows what the fill-up cost (#1482):** in the bubble's
  cash tip sheet, tap "−" first, then $5: the amount reads $5.00 and the confirm reads "Remove $5.00 cash tip".
  Tap $1: $6.00. Flip back to "+": the amount stays and the confirm reads "Add $6.00 cash tip". In the bubble's log,
  a gas fill-up row reads "Gas $NN.NN" (what was spent), with "$N.NN/gal" on the line under it when a price per
  gallon was entered; a fill-up with no gallons shows only "Gas $NN.NN". Broken = an amount button lowers the
  amount, "−" then $5 leaves $0.00 with the confirm disabled, or a gas row shows only the price per gallon.
  — Confirmed: 0/2
