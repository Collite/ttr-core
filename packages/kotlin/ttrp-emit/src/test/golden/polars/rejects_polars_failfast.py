import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
# --- ttrp prelude (generated; only helpers this program needs) ---
def _to_number(s, to, digits):
    away = "half_away_from_zero"
    if s.dtype == pl.String:
        text = s.str.strip_chars()
        rounded = text.cast(pl.Decimal(38, max(18, digits)), strict=False).round(digits, mode=away)
        found = pl.select(pl.coalesce(rounded.cast(to, strict=False), text.cast(to, strict=False))).to_series()
        return found if found.null_count() == s.null_count() else text.cast(to)
    if s.dtype == pl.Decimal:
        s = s.round(digits, mode=away)
    elif s.dtype.is_float():
        s = s.round(digits, mode="half_to_even" if to == pl.Int64 else away)
    return s.cast(to)
# --- island: returns_ingest ---
raw_1 = pl.read_csv("files/sales_2026.csv", schema={"customer": pl.String, "region": pl.String, "amount": pl.Float64})
checked_1 = raw_1.with_columns([pl.col("customer").map_batches(lambda s: _to_number(s, pl.Int64, 0), return_dtype=pl.Int64, is_elementwise=True).alias("returned_qty")])
b_1_t = checked_1.filter((pl.col("amount") > pl.lit(0)))
b_1_f = checked_1.filter((~pl.coalesce([(pl.col("amount") > pl.lit(0)), pl.lit(False)])))
b_1_t.write_ipc("out/clean_result.arrow", compat_level=pl.CompatLevel.oldest())
print(f"display clean_result: out/clean_result.arrow")
b_1_f.write_ipc("staging/returns_ingest.out.bad.arrow", compat_level=pl.CompatLevel.oldest())
