WITH s0 AS MATERIALIZED (
  SELECT p."order_number" AS k0
  FROM orders p
),
s1 AS MATERIALIZED (
  SELECT p.*,
         CAST(:owed AS BIGINT) AS c0
  FROM s0 p
),
s2 AS MATERIALIZED (
  SELECT p.*,
         (p.c0 IS NULL) AS c1,
         CAST(p.c0 AS BIGINT) AS c2
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         (((p.c2 > CAST(100 AS BIGINT))) IS TRUE) AS c3
  FROM s2 p
),
s4 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c3 THEN 1 ELSE 2 END AS c4
  FROM s3 p
),
s5 AS MATERIALIZED (
  SELECT p.*,
         CASE p.c4 WHEN 1 THEN CAST('high' AS TEXT) WHEN 2 THEN CAST('low' AS TEXT) END AS c5,
         CASE p.c4 WHEN 1 THEN CAST(COALESCE(CAST(p.c2 AS TEXT), '') AS TEXT) END AS c6,
         (chr(1) || chr(2) || chr(3) || chr(4) || chr(5) || chr(6) || chr(7) || chr(8) || chr(11) || chr(12) || chr(14) || chr(15) || chr(16) || chr(17) || chr(18) || chr(19) || chr(20) || chr(21) || chr(22) || chr(23) || chr(24) || chr(25) || chr(26) || chr(27) || chr(28) || chr(29) || chr(30) || chr(31)) AS c7
  FROM s4 p
),
s6 AS MATERIALIZED (
  SELECT p.*,
         (((NOT (p.c5 = 'low')) OR p.c5 IS NULL) IS TRUE) AS c8,
         (((p.c0 >= CAST(1 AS BIGINT) AND p.c0 < CAST(50 AS BIGINT))) IS TRUE) AS c9,
         CASE WHEN p.c1 THEN 'missing_input' END AS c10,
         CASE WHEN p.c1 THEN concat_ws(', ', CASE WHEN p.c1 THEN 'owed' END) END AS c11
  FROM s5 p
),
s7 AS MATERIALIZED (
  SELECT p.*,
         '{"bindings":[' || '{"name":"r","value":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c5, p.c7, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}' || '],"tables":[' || '{"table":"r","mode":"first","rows":[' || CASE WHEN p.c3 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"owed > 100","test":"true","actual":' || COALESCE(CAST((p.c2 > CAST(100 AS BIGINT)) AS TEXT), 'null') || '}}' END || ']}' || ',' || '{"table":"order","mode":"all","rows":[' || CASE WHEN p.c8 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"r","test":"not(\"low\"), null","actual":' || COALESCE('"' || replace(replace(replace(replace(replace(translate(p.c5, p.c7, repeat(' ', 28)), '\', '\\'), '"', '\"'), chr(10), '\n'), chr(13), '\r'), chr(9), '\t') || '"', 'null') || '}}' END || ',' || CASE WHEN p.c9 THEN '{"row":2,"fired":true}' ELSE '{"row":2,"fired":false,"failed":{"column":"owed","test":"[1..50)","actual":' || COALESCE(CAST(p.c0 AS TEXT), 'null') || '}}' END || ']}' || ']}' AS c12
  FROM s6 p
)
SELECT p.k0 AS "order_number",
       CASE CASE WHEN p.c10 IS NOT NULL THEN NULL WHEN r.n = 0 THEN 3 ELSE r.n END WHEN 1 THEN CAST('ask' AS TEXT) WHEN 2 THEN CAST('note' AS TEXT) WHEN 3 THEN CAST('nothing' AS TEXT) END AS route,
       CASE CASE WHEN p.c10 IS NOT NULL THEN NULL WHEN r.n = 0 THEN 3 ELSE r.n END WHEN 1 THEN CAST(COALESCE(p.c6, '') AS TEXT) END AS because,
       p.c10 AS ttr_refused,
       p.c11 AS ttr_refused_names,
       p.c12 AS ttr_explain
FROM s7 p JOIN (VALUES (0), (1), (2)) AS r(n) ON CASE WHEN p.c10 IS NOT NULL THEN r.n = 0 ELSE CASE r.n WHEN 0 THEN NOT (p.c8 OR p.c9) WHEN 1 THEN p.c8 WHEN 2 THEN p.c9 END END
ORDER BY p.k0, r.n
