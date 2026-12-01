status: active
issues: #1733

- **An offer whose pay wasn't read gets no verdict and no fake loss (#1733):** when a card's pay isn't read (the card and voice say "Pay unknown"), the shift's offer list and Recap show no net, $/hr or $/mi for that offer and no DECLINE/BAD verdict, instead of a negative net. Offers with pay read look exactly as before. In the DB: that offer's `offer_records` row has null `estNetPay`, `estDollarsPerHour`, `estDollarsPerMile` and `score`, quality `UNKNOWN`. After installing, older unread-pay offers (for example the 11-30 Instacart `$15` batch) refold the same way.
  - Confirmed: 0/2
