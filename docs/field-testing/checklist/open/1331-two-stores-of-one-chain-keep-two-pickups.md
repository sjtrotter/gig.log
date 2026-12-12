status: active
issues: #1331

- **A two-order job at two stores of one chain keeps two pickups (#1331):** on the next multi-order job whose stores
  share a first word but differ after it (an offer listing "Panera Bread" and "Panera - Corporate", for example),
  each order's pickup runs on its own pickup task. Working = the shift timeline shows two pickups, one per store
  name from the offer, and the second store's screens never relabel the first pickup. Broken = one pickup carrying
  the second store's name while the other store's pickup never starts. Desk: in the pull's db the job's two
  `PICKUP` tasks each end with a store whose chain matches their own offer store. — Confirmed: 0/2
