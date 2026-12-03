status: active
issues: #1056

- **The bubble's running total matches the pill after a pause and resume (#1056):** pause the dash when a delivery's
  receipt is on screen (or soon after), then resume from the pause sheet and stay on the waiting screen without taking
  an offer. Working = within a few seconds of the resume the bubble's shift total equals the pill's figure, without
  waiting for the next delivery to change it, and `app.log` has a DEBUG `Readmit doordash: the next frame read from now on is admitted`
  line (tag `Pipeline`) just after the resume. Broken = the bubble keeps the total from before the pause until the pill
  changes.
  - Confirmed: 0/2
