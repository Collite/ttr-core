import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
import os
import adbc_driver_postgresql.dbapi as _dbapi
import pyarrow as _pa
import pyarrow.compute as _pc
import pyarrow.ipc as _paipc

def _write_ipc(_table, _path):
    with _pa.OSFile(_path, "wb") as _f:
        with _paipc.new_file(_f, _table.schema) as _w:
            _w.write_table(_table)

def _numbers(_table):
    for _i, _field in enumerate(_table.schema):
        _told = _field.metadata or {}
        if _pa.types.is_integer(_field.type):
            _to = _pa.int64()
        elif _told.get(b"ADBC:postgresql:typname") == b"numeric":
            if b"POSTGRESQL:typmod" not in _told:
                raise RuntimeError("the digits of the column " + _field.name + " are not known: "
                                   "install adbc-driver-postgresql 1.13.0 or newer")
            _mod = int(_told[b"POSTGRESQL:typmod"]) - 4
            _to = _pa.decimal128(38, 20 if _mod < 0 else min(38, max(0, ((_mod & 2047) ^ 1024) - 1024)))
        else:
            continue
        _column = _table.column(_i)
        if isinstance(_column.type, _pa.BaseExtensionType):
            _column = _pa.chunked_array([_c.storage for _c in _column.chunks], _column.type.storage_type)
        try:
            if _pa.types.is_decimal(_to):
                if (_pc.max(_pc.utf8_length(_column)).as_py() or 0) > 76:
                    raise _pa.ArrowInvalid("too long")
                _column = _column.cast(_pa.decimal256(76, _to.scale))
            _column = _column.cast(_to)
        except _pa.ArrowInvalid:
            raise ValueError("a value of the column " + _field.name + " does not fit into " + str(_to)
                             + ": it has more digits, or it is no number. Cast it in a step, cast("
                             + _field.name + " as decimal(38, 6)), which rounds it, or to a float") from None
        _table = _table.set_column(_i, _pa.field(_field.name, _to, _field.nullable), _column)
    return _table

_conn = _dbapi.connect(os.environ["TTR_CONN_ERP_PG"])
try:
    _cur = _conn.cursor()
    _cur.execute("SET standard_conforming_strings = on")
    # temp table: accounts (from SQL)
    _cur.execute("""
CREATE TEMP TABLE "accounts" AS
SELECT account_id, branch_code, region
FROM erp.accounts
WHERE status = 'ACTIVE'
""")
    # temp table: sales_2026 (typed CSV → adbc_ingest COPY, temporary)
    _t_sales_2026 = pl.read_csv("files/sales_2026.csv", schema={"customer": pl.String, "region": pl.String, "amount": pl.Float64})
    _cur.adbc_ingest("sales_2026", _t_sales_2026.to_arrow(), mode="create", temporary=True)
    # output → out/main_result.arrow
    _cur.execute("""
WITH "checked_guard" AS (
  SELECT "customer", "region", "amount", ("customer" IS NULL OR (btrim("customer", E' \\t\\n\\r\\f\\x0B') ~ '^[+-]?[0-9]+$' AND btrim("customer", E' \\t\\n\\r\\f\\x0B')::numeric BETWEEN -9223372036854775808 AND 9223372036854775807)) AS "_ttrp_v1"
  FROM "sales_2026"
),
"checked_branch_t" AS (
  SELECT *
  FROM "checked_guard"
  WHERE "_ttrp_v1"
),
"checked_1" AS (
  SELECT "customer", "region", "amount", (CAST("customer" AS bigint)) AS "customer_id"
  FROM "checked_branch_t"
),
"sales_1" AS (
  SELECT *
  FROM "checked_1"
  WHERE "amount" > 0 AND "customer" IS NOT NULL
),
"j_1" AS (
  SELECT "accounts"."account_id", "accounts"."branch_code", "accounts"."region", "sales_1"."amount", "sales_1"."customer_id"
  FROM "accounts"
      INNER JOIN "sales_1" ON "accounts"."account_id" = "sales_1"."customer" AND "accounts"."branch_code" = "sales_1"."region"
),
"sums_1" AS (
  SELECT "region", SUM("amount") AS "total", AVG("amount") AS "avg_amt"
  FROM "j_1"
  GROUP BY "region"
)
SELECT *
FROM "sums_1"
WHERE "total" > 100000
""")
    _write_ipc(_numbers(_cur.fetch_arrow_table()), "out/main_result.arrow")
    # output → staging/low.arrow
    _cur.execute("""
WITH "checked_guard" AS (
  SELECT "customer", "region", "amount", ("customer" IS NULL OR (btrim("customer", E' \\t\\n\\r\\f\\x0B') ~ '^[+-]?[0-9]+$' AND btrim("customer", E' \\t\\n\\r\\f\\x0B')::numeric BETWEEN -9223372036854775808 AND 9223372036854775807)) AS "_ttrp_v1"
  FROM "sales_2026"
),
"checked_branch_t" AS (
  SELECT *
  FROM "checked_guard"
  WHERE "_ttrp_v1"
),
"checked_1" AS (
  SELECT "customer", "region", "amount", (CAST("customer" AS bigint)) AS "customer_id"
  FROM "checked_branch_t"
),
"sales_1" AS (
  SELECT *
  FROM "checked_1"
  WHERE "amount" > 0 AND "customer" IS NOT NULL
),
"j_1" AS (
  SELECT "accounts"."account_id", "accounts"."branch_code", "accounts"."region", "sales_1"."amount", "sales_1"."customer_id"
  FROM "accounts"
      INNER JOIN "sales_1" ON "accounts"."account_id" = "sales_1"."customer" AND "accounts"."branch_code" = "sales_1"."region"
),
"sums_1" AS (
  SELECT "region", SUM("amount") AS "total", AVG("amount") AS "avg_amt"
  FROM "j_1"
  GROUP BY "region"
)
SELECT *
FROM "sums_1"
WHERE NOT COALESCE("total" > 100000, FALSE)
""")
    _write_ipc(_numbers(_cur.fetch_arrow_table()), "staging/low.arrow")
    _conn.commit()
finally:
    _conn.close()
