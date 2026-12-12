status: active
issues: #1472

- **#1472 taps the dasher makes in a hurry have a 48 dp touch area, and the offer pop-up grows with large text.**
  **On-dash:** when an offer arrives, check the floating heads-up, the collapsed row in the shade and the
  expanded card. Working = the heads-up and the expanded card show Accept and Decline taller than before (48 dp)
  and whole; the collapsed row shows pay, store, any note and the countdown on one line with no buttons (expand it
  to act); nothing is cut off at 100 % font or at Android's largest font (the pop-up's text stops growing at
  160 % collapsed, 120 % heads-up and 110 % expanded; Accept and Decline keep growing). Broken = any view that
  cuts off the buttons, the pay, the store line or the rates row, or that the system shrinks.
  In the bubble, open Cash tip > Other, Expense and Odometer: the number keys are taller (48 dp). The commit
  button always stays in view; the key block scrolls when the bubble is too short for it. Note whether the bottom
  key row (., 0, backspace) shows without scrolling at normal font and at 150 %: a row you must scroll to reach is
  a finding to report. Broken = a mistyped neighbour key, or a commit button out of view. The goal sheet's
  presets, No goal and the -/+ buttons, the expense label chips, the Back arrows, and in the log the goal pill
  and a cash tip's Undo should each take one clean tap.
  - Confirmed: 0/2
