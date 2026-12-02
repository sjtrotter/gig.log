status: active
issues: #1715

- **No recognition notice for a platform without rules (#1715):** open a platform app whose rules the installed build
  does not carry (bundled or from the feed; the debug build bundles Instacart's, so Walmart Spark, or Instacart on a
  build without them) long enough to pass 50 distinct screens. Working = no recognition notice and no Home incident
  card for that platform, and `app.log` has a DEBUG `no screen rules, so no incident (#1715)` line where the
  `RecognitionHealth` WARN used to be. A platform with rules keeps its notice when its screens stop matching.
  - Confirmed: 0/2
