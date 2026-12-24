status: active
issues: #1601

- **A one-offer stacked job settles its own receipt (#1601):** a one-offer stack of two stops, with no other offer
  shown from the accept to the receipt, and the receipt read on the last drop. After the shift the receipt line does
  not ask to be matched; on the shift page the job's deliveries read "Receipt split" with an even (or by-store) split
  that adds up to the receipt, and Match on any other open receipt of the shift lists them locked as "Settled from
  receipt $X". Undo match on the job sheet puts the estimates back. Desk: one `#1601 job … settled r1` INFO line per such job, and the DEBUG
  `#1601 job … not settled: <gap>` lines say which clause held back the others. Broken = a stack with an offer shown
  mid-job settled anyway, shares that do not add up to the receipt, a settled row later re-priced, or a settled row
  reading "Matched by you".
  — Confirmed: 1/2
  - desk 11-21 (pull of the 11-20 shifts, build `c4ada68c`, DoorDash 8.108.11): the desk half seen working in the 11-20 pull, awaiting the developer's confirmation: shift 2's two-drop one-offer job logged `#1601 job … settled r1` at 2045¢, the offer's amount. The shift page needs the developer's eyes. Counter unchanged.
  - desk 12-24 (pull of 12-08 to 12-24, build `8a3296de`, DoorDash 8.111.12 and 8.112.10): desk half. `#1601 job … settled r1` for jobs 248 (1790¢), 258 (1581¢) and 322 (2580¢); each job's two delivery rows read `DROP_SHARE` and add up to its receipt ($8.95 + $8.95, $7.91 + $7.90, $12.90 + $12.90). Job 275 logged `not settled: STORE_MISSING` (its second drop has no store, #1771). The shift page's wording still needs the developer's eyes. Confirmed from the logs at the developer's instruction (2026-12-24).
  - recount 12-24 (the developer's standing rule: a pass checked in the pull counts), the desk 11-21 pass re-checked: `#1601 job …-32 settled r1: 2 drop(s), 2045¢`, rows $10.23 + $10.22. A second sighting of the desk half; the counter stays 1/2 because the remaining confirmation is the shift page, which needs the developer's eyes.
