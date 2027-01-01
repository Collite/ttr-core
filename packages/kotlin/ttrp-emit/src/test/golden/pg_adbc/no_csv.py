import os
import adbc_driver_postgresql.dbapi as _dbapi
import pyarrow as _pa
import pyarrow.compute as _pc
import pyarrow.csv as _pacsv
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
                             + ": it has more digits, or it is no number. Cast it in the SQL text, to a "
                             "decimal with fewer digits or to a float") from None
        _table = _table.set_column(_i, _pa.field(_field.name, _to, _field.nullable), _column)
    return _table

_conn = _dbapi.connect(os.environ["TTR_CONN_ERP_PG"])
try:
    _cur = _conn.cursor()
    # temp table: accounts (from SQL)
    _cur.execute("""
CREATE TEMP TABLE "accounts" AS
SELECT account_id
FROM erp.accounts
""")
    # output → out/accounts.arrow
    _cur.execute("""
SELECT * FROM "accounts"
""")
    _write_ipc(_numbers(_cur.fetch_arrow_table()), "out/accounts.arrow")
    _conn.commit()
finally:
    _conn.close()
