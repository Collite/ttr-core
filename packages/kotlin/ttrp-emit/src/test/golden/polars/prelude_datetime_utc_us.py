import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
# --- ttrp prelude (generated; only helpers this program needs) ---
def _ttrp_dt_utc_us(df, cols):
    return df.with_columns([pl.col(c).cast(pl.Datetime("us", "UTC")) for c in cols])
# --- island: dt ---
t = pl.read_csv("/data/t.csv", schema={"ts": pl.String})
cast = t.select([pl.col("ts").cast(pl.Datetime("us", "UTC"))])
