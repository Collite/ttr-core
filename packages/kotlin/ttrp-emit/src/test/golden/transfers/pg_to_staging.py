import os
import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
uri = os.environ["TTR_CONN_ERP_PG"]
df = pl.read_database_uri("SELECT account_id, branch_code, region FROM ttrp_staging.accounts", uri, engine="adbc")
df.write_ipc("staging/accounts.arrow")
