import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
# --- ttrp prelude (generated; only helpers this program needs) ---
def _sum(df, keys, values):
    kind = df.head(0).select(values.alias("")).dtypes[0]
    if kind == pl.Decimal:
        about = values.cast(pl.Float64).sum().abs().alias("")
        found = df.group_by(keys).agg(about) if keys else df.select(about)
        if (found[""].max() or 0) >= 0.99 * 10.0 ** (38 - kind.scale):
            raise ValueError(f"the sum of {values} has more than 38 digits, and a decimal has no room for "
                             "them: give it fewer digits after the point before, CAST(x AS decimal(38, 6)), "
                             "or make it a float, CAST(x AS float), here or in the SQL text that reads it")
    return pl.when(values.count() > 0).then(values.sum()).otherwise(None)
# --- island: grp ---
sales = pl.read_ipc("staging/sales.arrow")
sums = sales.group_by(["region"]).agg([_sum(sales, ["region"], pl.col("amount")).alias("total"), pl.col("amount").mean().alias("avg_amt"), pl.col("customer").drop_nulls().n_unique().cast(pl.Int64).alias("n_cust")])
