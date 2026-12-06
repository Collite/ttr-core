// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.nio.file.Files

/**
 * SB S1.1 T5 — parity with the editor: every case of `packages/semantics/src/__tests__/manifest-schemas.test.ts` that
 * reads `[schemas]`, over the same TOML text, gives the same handle → (`database`, `db-schema`, `dialect`) as the TS
 * `resolveManifest(parseManifest(text)).schemas`. The D9 collision rules are the editor's `validateManifest` and stay
 * there (SB architecture "Unchanged"); here the colliding handles only have to read as the editor reads them.
 */
class SchemaBindingsParitySpec :
    StringSpec({
        fun read(text: String): Pair<Map<String, Triple<String?, String?, String>>, List<LoadReportIssue>> {
            val manifest = Files.createTempDirectory("schema-parity").resolve("modeler.toml")
            Files.writeString(manifest, text)
            val (bindings, issues) = SchemaBindings.read(manifest)
            bindings.forEach { (handle, binding) -> binding.handle shouldBe handle }
            return bindings.mapValues { (_, b) -> Triple(b.database, b.dbSchema, b.dialect) } to issues
        }

        // manifest-schemas.test.ts `TOML`, verbatim.
        val toml =
            """

            [project]
            name = "hartland-metadata"
            version = "0.1.0"

            [schemas.dbo]
            database  = "WH"
            db-schema = "dbo"
            dialect   = "tsql"

            [schemas.sales]
            database  = "WH"
            db-schema = "sales"
            dialect   = "tsql"

            [schemas.core]
            database  = "core"
            db-schema = "public"
            dialect   = "postgres"

            [packages."shop.sales"]
            default-schema = "sales"

            [packages."shop.catalog"]
            default-schema = "dbo"

            [defaults]
            schema = "dbo"

            [lint]
            require-qualified-refs = true
            """.trimIndent()

        "the named-schemas manifest: three bindings, db-schema kept distinct, dialects as written" {
            val (bindings, issues) = read(toml)
            issues.shouldBeEmpty()
            bindings shouldBe
                mapOf(
                    "dbo" to Triple("WH", "dbo", "tsql"),
                    "sales" to Triple("WH", "sales", "tsql"),
                    "core" to Triple("core", "public", "postgres"),
                )
        }

        listOf(
            "a model code" to ("[schemas.db]\ndatabase = \"WH\"\ndb-schema = \"dbo\"\n" to "db"),
            "a kind keyword" to ("[schemas.table]\ndatabase = \"WH\"\ndb-schema = \"dbo\"\n" to "table"),
            "a package name" to
                (
                    "[schemas.shop]\ndatabase = \"WH\"\ndb-schema = \"dbo\"\n" +
                        "[packages.\"shop\"]\ndefault-schema = \"shop\"\n" to "shop"
                ),
        ).forEach { (clash, case) ->
            val (text, handle) = case
            "a handle equal to $clash reads as the editor reads it: no dialect is tsql" {
                val (bindings, issues) = read(text)
                issues.shouldBeEmpty()
                bindings shouldBe mapOf(handle to Triple("WH", "dbo", "tsql"))
            }
        }

        listOf(
            "a package default-schema without [schemas]" to "[packages.\"shop.sales\"]\ndefault-schema = \"nope\"\n",
            "no [schemas] / [packages] block" to "[project]\nname = \"x\"\n",
        ).forEach { (name, text) ->
            "$name: no binding, no issue" {
                val (bindings, issues) = read(text)
                bindings shouldBe emptyMap()
                issues.shouldBeEmpty()
            }
        }
    })
