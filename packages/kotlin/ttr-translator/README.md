# ttr-translator

The TTR-P translation core: island to Calcite RelNode to SQL and `plan.v1` payloads, with model joins and row-write
plans.

For an explicit ER-to-DB table mapping, the DB `TableScan` carries the table's logical namespace and name.
Attribute-to-column mappings supply the physical column names. PostgreSQL SQL renders the table name
unqualified and resolves it through the connection's search path. PostgreSQL SQL generation refuses a
statement that references distinct tables with the same unqualified name. Plan output keeps both table
identities, and SQL Server can emit their qualified names.

Reference: [ttr-translator](../../../docs/reference/units/ttr-translator.md).
