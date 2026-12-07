status: active
issues: #1494

- **Deep links still open, and a save's Back still closes its own screen (#1494).**
  A link from outside the app (the weekly-plan notification, the bubble's Settings or Add vehicle) now waits until
  the screen on top has finished opening or closing, then opens. A screen's own Back after a save closes only that
  screen. On the phone:
  - With the app open on any screen, tap the plan notification, then the bubble's Settings: each opens at once.
  - Swipe back from the screen edge and, while the screen slides, tap the bubble's Settings (when the bubble shows
    over the app): Settings opens once the swipe ends, over the screen you end on, and stays open.
  - In Settings → Garage, add a vehicle, retire one and restore one: each closes its screen as before.
  - In setup, Skip then Done closes setup as before. Leaving Costs after changing a value closes Costs.
  - In Recap's Month screen, a week row returns to Recap on that week.
  - Not working: a link that never opens (the shell waits forever), or a screen that stays open after its save.
  - Issue: #1494. Confirmed: 0/2 (awaiting field validation)
