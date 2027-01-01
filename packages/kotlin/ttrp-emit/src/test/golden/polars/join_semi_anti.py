import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
# --- ttrp prelude (generated; only helpers this program needs) ---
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
# --- island: joins ---
accounts = pl.read_ipc("staging/accounts.arrow")
sales = pl.read_ipc("staging/sales.arrow")
j = _join(accounts, sales, left_on=["account_id"], right_on=["customer"], how="inner")
js = _join(accounts, sales, left_on=["account_id"], right_on=["customer"], how="semi")
ja = _join(accounts, sales, left_on=["account_id"], right_on=["customer"], how="anti")
