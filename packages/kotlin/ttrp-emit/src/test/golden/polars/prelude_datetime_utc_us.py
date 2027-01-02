import polars as pl
if int(pl.__version__.split(".")[0]) < 2: raise SystemExit("this script needs Polars 2.0.0 or newer, and this Python has " + pl.__version__ + ": pip install 'polars>=2.0.0'")
# --- ttrp prelude (generated; only helpers this program needs) ---
def _to_date(s, to):
    if s.dtype.is_numeric():
        raise ValueError(f"{s.name}: a number stands where a date is asked for, and a number is not a date")
    if s.dtype != pl.String:
        return s.cast(to)
    text, day = s.str.strip_chars(" \t\n\r\x0c\x0b"), to == pl.Date
    form = r"^[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}" + ("$" if day else r"([T ][0-9]{1,2}:[0-9]{2}(:[0-9]{2}([.][0-9]{1,6})?)?Z?)?$")
    text = text.set(~text.str.contains(form), None)
    found = text.str.to_date("%Y-%m-%d", strict=False).cast(pl.Date if day else pl.Datetime("us", "UTC"))
    if not day:
        text = text.str.replace("T", " ").str.strip_suffix("Z")
        for time in ("%H:%M", "%H:%M:%S%.f"):
            more = text.str.to_datetime(f"%Y-%m-%d {time}", time_unit="us", time_zone="UTC", strict=False)
            found = found.fill_null(more)
    bad = found.null_count() - s.null_count()
    if bad:
        form = "date. Write 2026-09-18" if day else "timestamp. Write 2026-09-18, or 2026-09-18 10:30:00"
        raise ValueError(f"{s.name}: {bad} of {len(s)} texts are no {form}")
    return found.cast(to)
def _ttrp_dt_utc_us(df, cols):
    return df.with_columns([pl.col(c).cast(pl.Datetime("us", "UTC")) for c in cols])
# --- island: dt ---
t = pl.read_csv("/data/t.csv", schema={"ts": pl.String})
cast = t.select([pl.col("ts").map_batches(lambda s: _to_date(s, pl.Datetime("us", "UTC")), return_dtype=pl.Datetime("us", "UTC"), is_elementwise=True)])
