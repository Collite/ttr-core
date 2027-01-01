import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
# --- ttrp prelude (generated; only helpers this program needs) ---
def _join(left, right, left_on, right_on, **rest):
    for a, b in zip(left_on, right_on):
        types = {left.schema[a], right.schema[b]}
        if len(types) > 1 and all(t == pl.Decimal for t in types):
            widest = pl.Decimal(38, max(t.scale for t in types))
            left = left.with_columns(pl.col(a).cast(widest))
            right = right.with_columns(pl.col(b).cast(widest))
    return left.join(right, left_on=left_on, right_on=right_on, **rest)
# --- island: joins ---
accounts = pl.read_ipc("staging/accounts.arrow")
sales = pl.read_ipc("staging/sales.arrow")
j = _join(accounts, sales, left_on=["account_id"], right_on=["customer"], how="inner")
js = _join(accounts, sales, left_on=["account_id"], right_on=["customer"], how="semi")
ja = _join(accounts, sales, left_on=["account_id"], right_on=["customer"], how="anti")
