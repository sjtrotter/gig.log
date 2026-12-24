status: active
issues: #1823, #1140

- **#1823 DoorDash's Compose End dash confirm sheet is recognized:** DoorDash rebuilt the sheet that asks "Are you sure you want to end your dash?" (window `DialogWrapper`, buttons `Keep dashing` and `End dash`). Working = at a DoorDash end, the debug log shows `target=end_dash_confirm` within a second of the `DialogWrapper` window, and the census alarm stops naming `doordash.screen.end_dash_confirm`. Broken = the sheet's frames under `UNKNOWN`, or the census alarm still names the rule after a shift that ended on this sheet. Not expected: an end-shift tap event for this sheet (no click event arrives; #1140). — Confirmed: 0/2
