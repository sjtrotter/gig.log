status: active
issues: #1472

- **#1472 taps the dasher makes in a hurry have a 48 dp touch area, and the offer pop-up grows with large text.**
  **On-dash:** when an offer arrives, check the heads-up and the pulled-down card. Working = Accept and Decline
  are taller than before and both show whole, with nothing cut off at the bottom; at Android's largest font size
  the rows grow and the text is not clipped. Broken = the floating heads-up or the collapsed card cuts off the
  buttons (the collapsed card is now 6 dp taller), or the expanded card loses its bottom row.
  In the bubble, open Cash tip > Other, Expense and Odometer: the number keys are taller (48 dp). The commit
  button always stays in view; the key block scrolls when the bubble is too short for it. Note whether the bottom
  key row (., 0, backspace) shows without scrolling at normal font and at 150 %: a row you must scroll to reach is
  a finding to report. Broken = a mistyped neighbour key, or a commit button out of view. The goal sheet's
  presets, No goal and the -/+ buttons, the expense label chips, the Back arrows, and in the log the goal pill
  and a cash tip's Undo should each take one clean tap.
  - Confirmed: 0/2
