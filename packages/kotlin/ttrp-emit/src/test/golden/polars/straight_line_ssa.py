import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
# --- island: prep ---
sales = pl.read_csv("/data/files/sales.csv", schema={"customer": pl.String, "region": pl.String, "amount": pl.Float64})
sales_2 = sales.filter(((pl.col("amount") > pl.lit(0)) & pl.col("customer").is_not_null()))
kept = sales_2.select([pl.col("region"), pl.col("amount")])
