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
def _ttrp_decimal(df, col, precision, scale):
    return df.with_columns(pl.col(col).cast(pl.Decimal(precision, scale)))
# --- island: dec ---
t = pl.read_csv("/data/t.csv", schema={"amount": pl.Float64})
cast = t.select([pl.col("amount").map_batches(lambda s: _to_number(s, pl.Decimal(19, 2), 2), return_dtype=pl.Decimal(19, 2), is_elementwise=True)])
