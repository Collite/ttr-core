// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.model.DbColumn
import org.tatrman.ttr.metadata.model.DbSchema
import org.tatrman.ttr.metadata.model.DbTable
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.model.ModelVersion
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.QueryParameterDef
import org.tatrman.ttr.metadata.model.SchemaCode
import java.time.Instant
import org.tatrman.plan.v1.QualifiedName as WireName
import org.tatrman.plan.v1.SchemaCode as WireSchema

/** How the translator reads a saved query of the model. */
class SnapshotQueryHandleSpec :
    StringSpec({
        val tableName = QualifiedName(SchemaCode.DB, "dbo", "metrics")
        val id = QualifiedName(SchemaCode.DB, "dbo", "metrics.id")
        val table =
            DbTable("metrics", tableName, columns = listOf(DbColumn("id", id, table = tableName, dataType = "int")))

        fun query(
            name: String,
            sql: String,
            params: List<QueryParameterDef> = emptyList(),
            namespace: String = "query",
        ) = Query(
            name,
            QualifiedName(SchemaCode.DB, namespace, name),
            sourceLanguage = "SQL",
            sourceText = sql,
            parameters = params,
        )

        fun handle(vararg queries: Query) =
            SnapshotQueryHandle(
                Model(
                    ModelDescriptor("test", "test"),
                    ModelVersion("1", Instant.EPOCH),
                    mapOf("db" to DbSchema(tables = mapOf(tableName to table))),
                    emptyList(),
                    queries.associateBy { it.qname },
                ),
                SchemaCode.DB,
            )

        fun saved(name: String): WireName =
            WireName
                .newBuilder()
                .setSchemaCode(WireSchema.OBJ)
                .setNamespace("query")
                .setName(name)
                .build()

        "a query with parameters is read with them" {
            val floor = QueryParameterDef("floor", "int", defaultValue = "7")
            val sql = "SELECT id, {floor} AS least FROM db.dbo.metrics"
            val body = handle(query("above", sql, listOf(floor))).savedQueryBody(saved("above"))
            body.parameters.map { it.name } shouldContainExactly listOf("floor")
            shouldThrow<IllegalArgumentException> { handle(query("above", sql)).savedQueryBody(saved("above")) }
        }

        "a query is planned once" {
            val q = query("all", "SELECT id FROM db.dbo.metrics")
            val handle = handle(q)
            (handle.plan(q) === handle.plan(q)) shouldBe true
        }

        "two saved queries of one name are refused" {
            val sql = "SELECT id FROM db.dbo.metrics"
            shouldThrow<IllegalArgumentException> {
                handle(query("all", sql), query("all", sql, namespace = "other")).savedQueryBody(saved("all"))
            }.message.orEmpty() shouldContain "must identify one program"
        }
    })
