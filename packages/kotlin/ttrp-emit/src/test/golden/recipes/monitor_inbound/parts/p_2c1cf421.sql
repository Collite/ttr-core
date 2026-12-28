SELECT "run", "step", "line_id", "ordinal", "route", "refused", "as_of", "verdict_reason", "parameters_fp", "run_as", "written_at"
FROM (
  SELECT *
  FROM "monitor_inbound_verdict"
  WHERE "route" = 'remind'
) AS "_ttrp_part"
