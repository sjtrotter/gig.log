status: active
issues: #1312, #301

- 🆕 NEW — unassigning the LAST order of a job (DoorDash returns to "Finding offers") closes the job: the next accepted offer shows as a new job in the drill-down, not as an add-on to the abandoned one (#1312) — Confirmed: 0/2
  - desk 10-18 (pull of 10-14 to 10-18, build `09c70dba`): not exercised; no `TASK_UNASSIGNED` in the window.
  - desk 10-26 (pull of 10-18 evening to 10-25, build `d807d3f3`): not exercised as written. On 10-21 15:43 to 15:45 an H-E-B order was probably removed through support chat; no `TASK_UNASSIGNED` fired and the dash end stamped a phantom `PICKUP_CONFIRMED`. Evidence on #301.
  - desk 11-12 (pull of 11-07 and 11-11, builds `9064004e.dirty` and `96fa4a89.dirty`, DoorDash 8.106.9): not exercised; no `TASK_UNASSIGNED`. Counter unchanged.
  - desk 12-24 (pull of 12-08 to 12-24, build `8a3296de`): two pickup-phase unassigns on 12-21 (seq 7858, 12:03:26; seq 8077, 19:27:50), no confirm, completion or delivery row for either. Both were the shift's last act, so the next-offer half is untested. Counter unchanged.
