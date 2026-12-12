status: active
issues: #1347

- **The waiting time restarts on a resume, not on a declined offer (#1347):** pause the dash for a few
  minutes, resume it, then let an offer come and decline it (or let it expire). Working = right after the
  resume the bubble's waiting card counts from about 0:00 (the paused minutes are not in it), and after the
  decline it keeps counting from the resume instead of dropping back to 0:00. A delivery completed after the
  resume still restarts it, as before. Broken = the waiting time still includes the pause, or it drops to 0:00
  when you decline an offer.
  — Confirmed: 0/2
