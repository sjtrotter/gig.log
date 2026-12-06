status: active
issues: #1776

- **A two-order shop stays one job until both customers are delivered (#1776):** on the next DoorDash offer that
  reads `Shop for 2 orders (…)` and `Multiple dropoffs (2 stops)` at one store, accept it and deliver both. Working =
  after the first customer's drop the job stays open: an add-on accepted between the two drops joins that job (the
  shift page shows both drops and the add-on under one job), and the job closes only after the second customer's
  drop. Desk: no `#1601 job … not settled: DROP_COUNT` line after the first drop, and the DEBUG `#1458 job … left
  open after drop … outstanding=1` line instead; the add-on's accept does not mint a new job. Broken = the job
  closes after the first drop, the whole offer's pay lands on that one drop, or the add-on starts a new job.
  — Confirmed: 0/2
