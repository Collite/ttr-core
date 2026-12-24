# Uvolnění objednávky

## O čem recept rozhoduje

- `hold_sales`: stock shortfall or price difference (podrobnosti: `shortfall`, `price_differences`)
- `hold_ar`: overdue invoices (podrobnosti: `overdue`)
- `release_confirmed`: all checks passed; above the confirmation threshold
- `release`: all checks passed

## Co čte

- `er.entity.customer_price`
- `er.entity.inventory`
- `er.entity.invoice`
- Objednávka (`er.entity.order`)
- `er.entity.price_list`
- `er.entity.sales_line`
- `er.entity.warehouse_outage`

## Parametry

- Tolerance ceny (`tolerance`) = `0.01` (decimal)
- `confirmation_threshold` = `50000` (decimal)

## Režim

`per-candidate`
