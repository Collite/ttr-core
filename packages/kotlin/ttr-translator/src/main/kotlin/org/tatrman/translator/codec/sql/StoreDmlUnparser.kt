// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import org.tatrman.translate.v1.SqlDialect as SqlDialectProto
import org.tatrman.plan.v1.MergeMode
import org.tatrman.plan.v1.SpreadStrategy
import org.tatrman.plan.v1.StoreNode
import org.tatrman.plan.v1.WriteMode

/**
 * Assemble SQL DML for a [StoreNode] (MD writeback, plan S5-B) around its already-unparsed RHS SELECT.
 *
 * A StoreNode is a write plan with no query-RelNode form, so it can't go through Calcite's
 * `RelToSqlConverter` (which only emits SELECT, and can't emit MERGE at all). The caller
 * ([org.tatrman.translator.orchestrator.Translator] `unparseStoreDml`) decodes only the child
 * (`store.input`, the RHS read plan) through the SAME read path — decode → optimize →
 * [RelToSqlUnparser] — and hands the resulting [RelToSqlUnparser.UnparsedSql] plus its output column
 * names here. Those columns (the decoded RelNode's row type) ARE the physical target columns, in order:
 * the producer (`MdWriteLowering`) projects the write-shaped row (grain keys + measure [+ long-shape
 * code constant] [+ valid flag]) named to match the target table. This object is pure string assembly —
 * no Calcite, no framework — so the DML shapes are unit-testable in isolation.
 *
 * The inner SELECT is evaluated **once** via a data-modifying CTE (`WITH _src AS (<select>) …`), so a
 * parametrised RHS binds its `?`s once and in one order (carried through unchanged). Each mode is a
 * single statement:
 *   - REPLACE    → materialize (`C := e`): `DELETE FROM t` (all) then insert the whole RHS — a full-table
 *                  replace; the only mode with no grain-key match (it clears everything).
 *   - DIFF       → `INSERT INTO t (cols) <select>` — append a delta row; the read view SUMs per key.
 *   - OVERWRITE  → assign: delete the matching grain keys, then insert (current-state replace);
 *                  accumulate (`+=`): read-modify-write (UPDATE existing + insert the fresh keys).
 *   - INVALIDATE → flip prior live rows (`valid_column` = false) for the written keys, then insert the
 *                  new rows live (assign only; `+=` under invalidate is deferred to S5C).
 *   - DELETE (`-=`, `delete_keys`) → keys-only anti-join: OVERWRITE physically deletes the matching grain
 *                  keys; INVALIDATE flips them to superseded (no insert). Never a value subtraction (R29).
 *
 * **Postgres only.** The data-modifying-CTE / row-value-`IN` shapes are Postgres-specific (MSSQL has no
 * DELETE-in-CTE); this is the S5-B round-trip dialect. Other dialects throw — write DML for
 * MSSQL/MySQL/DuckDB is a recorded follow-up, not silently mis-emitted.
 *
 * **Identifier constraint (review-071 R3, tracked follow-up).** The target table + column names come
 * from the cubelet's md2db binding and are interpolated **unquoted**. This is correct only while every
 * bound identifier is a valid bare lowercase identifier (`[a-z_][a-z0-9_]*`, non-reserved) — which the
 * S5-B/S5C bindings all are. A mixed-case (`OrderQty`) or reserved (`order`) column would mis-case or
 * fail. Blanket-quoting is deferred deliberately: the inner `_src` SELECT is emitted by the *translator*
 * (Calcite), so any quoting here must be verified consistent with how it quotes the same identifier in
 * that subquery — a check that needs a mixed-case fixture against live PG, not a blind wrap.
 * The target's physical schema is quoted: it is written as the model binds it, and the read path quotes it too.
 */
object StoreDmlUnparser {
    fun assemble(
        store: StoreNode,
        innerSelect: RelToSqlUnparser.UnparsedSql,
        columns: List<String>,
        dialect: SqlDialectProto,
    ): RelToSqlUnparser.UnparsedSql = assemble(store, innerSelect, columns, dialect, physicalSchema = null)

    /** [assemble] for a target that lives in [physicalSchema] (`null`: written by its bare name). */
    internal fun assemble(
        store: StoreNode,
        innerSelect: RelToSqlUnparser.UnparsedSql,
        columns: List<String>,
        dialect: SqlDialectProto,
        physicalSchema: String?,
    ): RelToSqlUnparser.UnparsedSql {
        if (dialect != SqlDialectProto.POSTGRESQL) {
            throw UnsupportedOperationException(
                "StoreNode DML is Postgres-only in S5-B (dialect=$dialect); other engines are a follow-up",
            )
        }
        // The schema stands in front of the table everywhere, also where the table qualifies a column.
        val schema = physicalSchema?.let { "\"${it.replace("\"", "\"\"")}\"." }.orEmpty()
        val target = schema + store.target.name
        val keys = store.grainKeyColumnsList.toList()
        // REPLACE (materialize) clears the whole table — it needs no grain-key match key. Every other
        // mode matches/updates rows by grain key, so those keys must be present and projected.
        if (store.mode != WriteMode.REPLACE) {
            require(keys.isNotEmpty()) { "StoreNode.grain_key_columns must be non-empty (the match/conflict key)" }
            require(columns.containsAll(keys)) {
                "grain_key_columns $keys must all be projected by the RHS SELECT (columns=$columns)"
            }
        }
        val merge = if (store.merge == MergeMode.ACCUMULATE) MergeMode.ACCUMULATE else MergeMode.ASSIGN
        val select = innerSelect.sql

        // R29 delete (`C -= e`): an anti-join on grain keys, no insert. `input` projects only the keys
        // (so `columns == keys`); the journaling `mode` selects the physical shape.
        if (store.deleteKeys) {
            require(keys.isNotEmpty()) { "a delete StoreNode needs grain_key_columns (the anti-join key)" }
            val dml = deleteDml(store, target, keys, select)
            return RelToSqlUnparser.UnparsedSql(sql = dml, dynamicParamOrder = innerSelect.dynamicParamOrder)
        }

        // R21 PROPORTIONAL spread is a distinct read-modify DML (scale existing rows by the coarse
        // value ÷ their current total). EQUAL spread is producer-realized as a plain N-row write, so it
        // never sets `spread` and falls through to the ordinary mode switch below.
        if (store.spread == SpreadStrategy.SPREAD_PROPORTIONAL) {
            val dml = proportionalSpread(store, target, keys, select)
            return RelToSqlUnparser.UnparsedSql(sql = dml, dynamicParamOrder = innerSelect.dynamicParamOrder)
        }

        val dml =
            when (store.mode) {
                WriteMode.REPLACE -> replaceAll(target, columns, select)
                // DIFF stores per-grain deltas (the read view SUMs them). `+=` appends the raw value as a
                // delta; `=` must land the running sum AT the value, so it appends `value − current_sum`
                // (T-R1-4) — appending the raw value would make `=` behave as `+=`.
                WriteMode.DIFF ->
                    if (merge ==
                        MergeMode.ACCUMULATE
                    ) {
                        insertSelect(target, columns, select)
                    } else {
                        diffAssign(store, target, columns, keys, select)
                    }
                WriteMode.OVERWRITE ->
                    when (merge) {
                        MergeMode.ACCUMULATE -> overwriteAccumulate(store, target, columns, keys, select)
                        else -> overwriteAssign(target, columns, keys, select)
                    }
                WriteMode.INVALIDATE -> {
                    if (merge == MergeMode.ACCUMULATE) {
                        throw UnsupportedOperationException("`+=` under invalidate journaling is deferred (S5C)")
                    }
                    invalidateAssign(store, target, columns, keys, select)
                }
                else -> throw UnsupportedOperationException("StoreNode.mode is unset (WRITE_MODE_UNSPECIFIED)")
            }
        return RelToSqlUnparser.UnparsedSql(sql = dml, dynamicParamOrder = innerSelect.dynamicParamOrder)
    }

    /**
     * PROPORTIONAL spread (R21): distribute the coarse RHS value across the target's existing rows for
     * the pinned grain keys, in proportion to their current measure values. A read-modify UPDATE:
     *
     *   WITH _src AS (<pinned coords + coarse measure>)
     *   UPDATE t SET m = _src.m * t.m / _tot.s
     *   FROM _src JOIN (SELECT keys, sum(m) s FROM t GROUP BY keys) _tot ON _tot.keys = _src.keys
     *   WHERE t.keys = _src.keys
     *
     * `keys` are the PINNED grain columns (the group/match key); the free `spread_columns` are summed
     * over and never appear in `_src`. A key whose current total is 0 has no proportions to distribute
     * by — the `WHERE … AND _tot.s <> 0` guard (T-R1-5) leaves those rows **untouched** (0 stays 0)
     * instead of setting every one to NULL (which the earlier `/ NULLIF(_tot.s, 0)` did). OVERWRITE/
     * ASSIGN only: proportional spread under `+=` or diff/invalidate journaling is a follow-up (S5C).
     */
    private fun proportionalSpread(
        store: StoreNode,
        target: String,
        keys: List<String>,
        select: String,
    ): String {
        if (store.mode != WriteMode.OVERWRITE) {
            throw UnsupportedOperationException(
                "PROPORTIONAL spread is OVERWRITE-only in S5-B.2 (mode=${store.mode}); diff/invalidate spread is a follow-up",
            )
        }
        if (store.merge == MergeMode.ACCUMULATE) {
            throw UnsupportedOperationException("PROPORTIONAL spread under `+=` is a follow-up (S5C)")
        }
        val measure = store.measureColumn
        require(measure.isNotBlank()) { "PROPORTIONAL spread needs StoreNode.measure_column" }
        val keyJoin = { a: String, b: String -> keys.joinToString(" AND ") { "$a.$it = $b.$it" } }
        val groupKeys = keys.joinToString(", ")
        return "WITH _src AS ($select) " +
            "UPDATE $target AS t " +
            "SET $measure = _src.$measure * t.$measure / _tot.s " +
            "FROM _src JOIN (SELECT $groupKeys, sum($measure) AS s FROM $target GROUP BY $groupKeys) _tot " +
            "ON ${keyJoin("_tot", "_src")} " +
            "WHERE ${keyJoin("t", "_src")} AND _tot.s <> 0"
    }

    /**
     * REPLACE (materialize, R26/R27): evaluate the RHS read once, clear the entire target, then insert
     * the whole result — the backing table becomes exactly the RHS. `_del AS (DELETE FROM t)` (no WHERE)
     * is a data-modifying CTE, so it always runs to completion; `_src` reads the source fact tables (never
     * the target), so there is no snapshot conflict. `TRUNCATE` can't appear in a CTE, so DELETE-all is used.
     */
    private fun replaceAll(
        target: String,
        columns: List<String>,
        select: String,
    ): String {
        val cols = columns.joinToString(", ")
        return "WITH _src AS ($select), " +
            "_del AS (DELETE FROM $target) " +
            "INSERT INTO $target ($cols) SELECT $cols FROM _src"
    }

    /**
     * R29 delete (`C -= e`): remove the grain cells of `e` from the target — a keys-only anti-join, never a
     * value subtraction. The RHS projects only the grain-key columns. Per the target's journaling mode:
     *   - **OVERWRITE** → a physical `DELETE FROM t WHERE (keys) IN (SELECT keys FROM _src)`.
     *   - **INVALIDATE** → flip the currently-live matching rows to superseded (`valid_column = false`); no
     *     delete (SCD-2 keeps history). Version/authorship technical-column fill is S5C-B.4.
     *   - **DIFF** → undefined (a delta can't be un-appended) — the frontend already raised `TTRP-MD-017`; a
     *     StoreNode should never reach here, so it is a hard error, not silent.
     */
    private fun deleteDml(
        store: StoreNode,
        target: String,
        keys: List<String>,
        select: String,
    ): String =
        when (store.mode) {
            WriteMode.OVERWRITE ->
                "WITH _src AS ($select) DELETE FROM $target WHERE ${rowValueIn(keys)}"
            WriteMode.INVALIDATE -> {
                val valid = store.validColumn
                require(valid.isNotBlank()) { "INVALIDATE delete needs StoreNode.valid_column" }
                "WITH _src AS ($select) UPDATE $target SET $valid = false " +
                    "WHERE ${rowValueIn(keys)} AND $valid = true"
            }
            else ->
                throw UnsupportedOperationException(
                    "delete is defined for OVERWRITE / INVALIDATE only (mode=${store.mode}); diff `-=` is TTRP-MD-017",
                )
        }

    /** DIFF `+=`: `INSERT INTO t (cols) <select>` — a pure append; the read view SUMs per grain key. */
    private fun insertSelect(
        target: String,
        columns: List<String>,
        select: String,
    ): String = "INSERT INTO $target (${columns.joinToString(", ")}) $select"

    /**
     * DIFF `=` (assign, T-R1-4): a diff-journaled cubelet stores deltas, so assigning an absolute value
     * means appending the delta that lands the running sum exactly at it — `value − current_sum` per
     * grain key. Every non-measure column passes through; the measure column becomes
     * `_src.m − COALESCE((SELECT SUM(m) FROM t WHERE <keys match>), 0)`. Wide only (a long-shape diff is
     * already `md/diff-long-unsupported` on the read side).
     */
    private fun diffAssign(
        store: StoreNode,
        target: String,
        columns: List<String>,
        keys: List<String>,
        select: String,
    ): String {
        val measure = store.measureColumn
        require(measure.isNotBlank()) { "DIFF `=` needs StoreNode.measure_column to compute the delta" }
        val cols = columns.joinToString(", ")
        val keyMatch = keys.joinToString(" AND ") { "_cur.$it = _src.$it" }
        val proj =
            columns.joinToString(", ") { col ->
                if (col == measure) {
                    "_src.$measure - COALESCE((SELECT SUM(_cur.$measure) FROM $target AS _cur WHERE $keyMatch), 0)"
                } else {
                    "_src.$col"
                }
            }
        return "WITH _src AS ($select) INSERT INTO $target ($cols) SELECT $proj FROM _src"
    }

    /**
     * OVERWRITE assign: evaluate the RHS once, delete the rows it targets by grain key, then insert
     * the fresh rows — a constraint-free current-state replace (no unique index required on the target).
     */
    private fun overwriteAssign(
        target: String,
        columns: List<String>,
        keys: List<String>,
        select: String,
    ): String {
        val cols = columns.joinToString(", ")
        return "WITH _src AS ($select), " +
            "_del AS (DELETE FROM $target WHERE ${rowValueIn(keys)}) " +
            "INSERT INTO $target ($cols) SELECT $cols FROM _src"
    }

    /**
     * OVERWRITE accumulate (`+=`): add the delta to existing cells (read-modify-write) and insert the
     * grain keys that don't exist yet. Needs the measure column to know which cell accumulates.
     */
    private fun overwriteAccumulate(
        store: StoreNode,
        target: String,
        columns: List<String>,
        keys: List<String>,
        select: String,
    ): String {
        val measure = store.measureColumn
        require(measure.isNotBlank()) { "OVERWRITE `+=` needs StoreNode.measure_column" }
        val cols = columns.joinToString(", ")
        val keyEq = keys.joinToString(" AND ") { "$target.$it = _src.$it" }
        return "WITH _src AS ($select), " +
            "_upd AS (UPDATE $target SET $measure = $target.$measure + _src.$measure FROM _src " +
            "WHERE $keyEq RETURNING ${keys.joinToString(", ") { "$target.$it" }}) " +
            "INSERT INTO $target ($cols) SELECT $cols FROM _src WHERE ${rowValueIn(keys, negate = true, from = "_upd")}"
    }

    /**
     * INVALIDATE assign: flip prior live rows to superseded (`valid_column` = false) for the written
     * keys, then insert the new rows (the RHS projects the live-flag = true). Temporal / SCD-2 style.
     */
    private fun invalidateAssign(
        store: StoreNode,
        target: String,
        columns: List<String>,
        keys: List<String>,
        select: String,
    ): String {
        val valid = store.validColumn
        require(valid.isNotBlank()) { "INVALIDATE journaling needs StoreNode.valid_column" }
        val cols = columns.joinToString(", ")
        return "WITH _src AS ($select), " +
            "_inv AS (UPDATE $target SET $valid = false WHERE ${rowValueIn(keys)} AND $valid = true) " +
            "INSERT INTO $target ($cols) SELECT $cols FROM _src"
    }

    /**
     * `(k1, k2) IN (SELECT k1, k2 FROM <from>)` — row-value membership (Postgres). The RHS `_src` columns
     * are already typed to the physical target columns by the producer (`MdWriteLowering` casts each grain
     * literal to its domain type — e.g. a `date` grain member becomes `CAST(… AS DATE)`), so the match is a
     * like-typed comparison with no coercion surprises.
     */
    private fun rowValueIn(
        keys: List<String>,
        negate: Boolean = false,
        from: String = "_src",
    ): String {
        val tuple = keys.joinToString(", ")
        val op = if (negate) "NOT IN" else "IN"
        val lhs = if (keys.size == 1) tuple else "($tuple)"
        return "$lhs $op (SELECT $tuple FROM $from)"
    }
}
