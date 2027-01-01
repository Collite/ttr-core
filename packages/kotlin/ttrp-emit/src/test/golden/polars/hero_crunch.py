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
def _one_type(types):
    types = {t for t in types if t != pl.Null}
    if len(types) < 2 or any(t is None or not t.is_numeric() for t in types):
        return None
    digits = [t.scale for t in types if t == pl.Decimal]
    if any(t.is_float() for t in types):
        return pl.Float64
    return pl.Decimal(38, max(digits)) if digits else None
def _join(left, right, left_on, right_on, how, suffix="_right"):
    one = [_one_type([left.schema[a], right.schema[b]]) for a, b in zip(left_on, right_on)]
    if all(t is None for t in one):
        return left.join(right, left_on=left_on, right_on=right_on, how=how, suffix=suffix)
    by = [f"_ttrp_key{i}" for i in range(len(one))]
    copies = lambda names: [(pl.col(n) if t is None else pl.col(n).cast(t)).alias(k) for n, t, k in zip(names, one, by)]
    left, right = left.with_columns(copies(left_on)), right.with_columns(copies(right_on))
    if how in ("inner", "left"):
        right = right.drop(set(right_on))
    if how == "right":
        left = left.drop(set(left_on))
    found = left.join(right, on=by, how=how, suffix=suffix)
    return found.drop([c for c in found.columns if c.startswith("_ttrp_key")])
# --- island: crunch ---
accounts = pl.read_ipc("staging/crunch.in.accounts.arrow")
raw_1 = pl.read_csv("files/sales_2026.csv", schema={"customer": pl.String, "region": pl.String, "amount": pl.Float64})
checked_guard = raw_1.with_columns([(pl.col("customer").is_null() | (pl.col("customer").str.strip_chars(" \t\n\r\x0c\x0b").str.contains(r"^[+-]?[0-9]+$") & pl.col("customer").str.strip_chars(" \t\n\r\x0c\x0b").cast(pl.Int64, strict=False).is_not_null())).alias("_ttrp_v1")])
checked_branch_t = checked_guard.filter(pl.col("_ttrp_v1"))
checked_branch_f = checked_guard.filter((~pl.coalesce([pl.col("_ttrp_v1"), pl.lit(False)])))
checked_1 = checked_branch_t.with_columns([pl.col("customer").str.strip_chars(" \t\n\r\x0c\x0b").cast(pl.Int64, strict=False).alias("customer_id")]).select(pl.all().exclude("^_ttrp_v[0-9]+$"))
checked_reject = checked_branch_f.with_columns([pl.when((~pl.col("_ttrp_v1"))).then(pl.lit("TTRP-RJ-001")).otherwise(None).alias("_ttrp_reject_code"), pl.when((~pl.col("_ttrp_v1"))).then(pl.lit("customer_id")).otherwise(None).alias("_ttrp_reject_expr")]).select(pl.all().exclude("^_ttrp_v[0-9]+$"))
sales_1 = checked_1.filter(((pl.col("amount") > pl.lit(0)) & pl.col("customer").is_not_null()))
j_1 = _join(accounts, sales_1, left_on=["account_id", "branch_code"], right_on=["customer", "region"], how="inner")
sums_1 = j_1.group_by(["region"]).agg([_sum(j_1, ["region"], pl.col("amount")).alias("total"), pl.col("amount").mean().alias("avg_amt")])
b_1_t = sums_1.filter((pl.col("total") > pl.lit(100000)))
b_1_f = sums_1.filter((~pl.coalesce([(pl.col("total") > pl.lit(100000)), pl.lit(False)])))
b_1_t.write_ipc("out/main_result.arrow", compat_level=pl.CompatLevel.oldest())
print(f"display main_result: out/main_result.arrow")
b_1_f.write_ipc("staging/crunch.out.low.arrow", compat_level=pl.CompatLevel.oldest())
checked_reject.write_ipc("staging/crunch.out.rejects.arrow", compat_level=pl.CompatLevel.oldest())
# --- ttrp partition counts (RJ-P5 eighth conform point) ---
import json
_ttrp_counts = {"sites": [
    {"site": "checked", "in": raw_1.height, "processed": checked_1.height, "rejects": checked_reject.height}
]}
with open("counts.json", "w") as _ttrp_f:
    json.dump(_ttrp_counts, _ttrp_f, indent=2)
