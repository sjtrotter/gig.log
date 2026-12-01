status: active
issues: #1506

- **2026's mileage deduction uses 72.5¢ to June 30 and 76¢ from July 1 (#1506):** from Settings → Data & Privacy → Export Data, open `summary.csv`. The `tax_year,2026` group lists two rate periods, each as `rate_period_start`, `rate_period_end`, `irs_business_rate_per_mile` and `rate_period_miles`: 2026-01-01 to 2026-06-30 at 0.725, then 2026-07-01 to 2026-12-31 at 0.760. The two `rate_period_miles` add up to `total_deductible_miles`. `estimated_mileage_deduction` equals the first period's miles × 0.725 plus the second's × 0.76, within a cent. A shift that started on June 30 and ran past midnight counts in the first period. The 2025 group is unchanged: one `irs_business_rate_per_mile,0.700` line and no `rate_period_` lines.
  - Confirmed: 0/2
