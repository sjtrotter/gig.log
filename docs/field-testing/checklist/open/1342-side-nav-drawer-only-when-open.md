status: active
issues: #1342

- **The side-nav drawer is recognized only while it is open (#1342):** open the DoorDash side menu once during a
  shift, and use a main-window sheet that has no rule of its own (the decline sheet's "Pause offers from this store",
  the zone-switch prompt). The shopping list opened from an offer card is a separate, unfixed case. Working = the open menu files under
  `captures/doordash/accessibility.window/side_nav_drawer/`, every capture there shows the menu drawn over the
  screen, and each new sheet lands under `UNKNOWN/` (one capture per distinct layout) instead of disappearing.
  Broken = a `side_nav_drawer` capture with the menu closed, a sheet you used with no capture at all, or the open
  menu captured as `UNKNOWN` (the open scrim signal missing on this build). Desk: count `side_nav_drawer` captures
  with the menu closed; the target is zero. — Confirmed: 0/2
