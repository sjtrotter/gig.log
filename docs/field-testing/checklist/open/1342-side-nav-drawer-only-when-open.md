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
  - desk 12-24 (pull of 12-08 to 12-24, build `8a3296de` and `d0281b2c`, DoorDash 8.110.7 to 8.112.10): MIXED. All 3 `side_nav_drawer` captures show the menu open (12-09, 12-13 14:02:44, 12-22 18:02:43); none closed. The open menu was captured once as UNKNOWN (`UNKNOWN/2026-12-13_14-02-55-754…b90a25`), its content container not clickable, 1 s after a `LauncherActivity` relaunch. Counter unchanged.
