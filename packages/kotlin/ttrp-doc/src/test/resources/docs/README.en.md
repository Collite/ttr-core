# Releasing a placed order

## What this recipe decides

- `hold_sales`: stock shortfall or price difference (details: `shortfall`, `price_differences`)
- `hold_ar`: overdue invoices (details: `overdue`)
- `release_confirmed`: all checks passed; above the confirmation threshold
- `release`: all checks passed

## What it reads

- `er.entity.customer_price`
- `er.entity.inventory`
- `er.entity.invoice`
- Order (`er.entity.order`)
- `er.entity.price_list`
- `er.entity.sales_line`
- `er.entity.warehouse_outage`

## Parameters

- Tolerance (`tolerance`) = `0.01` (decimal)
- `confirmation_threshold` = `50000` (decimal)

## Mode

`per-candidate`
