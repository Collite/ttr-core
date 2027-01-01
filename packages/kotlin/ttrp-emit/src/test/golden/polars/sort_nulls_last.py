import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
# --- island: srt ---
sums = pl.read_ipc("staging/sums.arrow")
ranked = sums.sort(by=["total", "region"], descending=[True, False], nulls_last=True)
