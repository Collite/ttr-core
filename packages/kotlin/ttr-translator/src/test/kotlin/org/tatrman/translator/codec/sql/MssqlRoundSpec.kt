// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.FixtureModel
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult

/**
 * `ROUND(x)` alone is an error on SQL Server, which wants the number of digits, so it is written `ROUND(x, 0)` there.
 * The other databases take it as it is, and PostgreSQL has no `ROUND(x, 0)` for a double precision.
 */
class MssqlRoundSpec :
    StringSpec({
        val translator = Translator(FixtureModel.tfHandle())

        fun written(
            value: String,
            dialect: SqlDialect,
        ): String {
            val parsed = translator.parseToRelNode("SELECT $value AS X FROM A a", Language.SQL)
            parsed.shouldBeInstanceOf<ParseResult.Success>()
            val text = translator.unparseFromRelNode(parsed.plan, Language.SQL, dialect, false)
            text.shouldBeInstanceOf<UnparseResult.Success>()
            return text.output.replace(Regex("""\s+"""), " ").trim()
        }

        "one argument gets its 0 on SQL Server" {
            written("ROUND(a.ID * 1.5)", SqlDialect.MSSQL) shouldContain "ROUND([ID] * 1.5, 0)"
            written("CAST(ROUND(a.ID * 1.5) AS int)", SqlDialect.MSSQL) shouldContain "CAST(ROUND([ID] * 1.5, 0) AS INT"
            written("ROUND(ROUND(a.ID * 1.5) / 2.0)", SqlDialect.MSSQL) shouldContain
                "ROUND(ROUND([ID] * 1.5, 0) / 2.0, 0)"
        }

        "two arguments stay as they are written" {
            written("ROUND(a.ID * 1.5, 1)", SqlDialect.MSSQL) shouldContain "ROUND([ID] * 1.5, 1)"
        }

        "PostgreSQL and DuckDB keep the one argument" {
            for (dialect in listOf(SqlDialect.POSTGRESQL, SqlDialect.DUCKDB)) {
                withClue("$dialect") { written("ROUND(a.ID * 1.5)", dialect) shouldContain "ROUND(\"ID\" * 1.5)" }
            }
        }
    })
