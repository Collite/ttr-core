import os
import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
df = pl.read_ipc("staging/low_regions.arrow")
df.write_database(table_name="public.low_regions", connection=os.environ["TTR_CONN_ERP_PG"], engine="adbc", if_table_exists="replace")
