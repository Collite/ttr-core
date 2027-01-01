import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
# --- island: plain ---
t = pl.read_csv("/data/t.csv", schema={"x": pl.Int64})
kept = t.filter((pl.col("x") > pl.lit(0)))
