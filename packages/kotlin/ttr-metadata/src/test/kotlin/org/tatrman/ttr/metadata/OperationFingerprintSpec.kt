// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import org.tatrman.ttr.metadata.source.YamlFileSource
import org.tatrman.ttr.metadata.world.AutomationFingerprints
import org.tatrman.ttr.metadata.world.ModelReads
import org.tatrman.ttr.yaml.CanonicalYaml
import java.nio.file.Files

/** An operation's fingerprint covers the content of what the operation names. */
class OperationFingerprintSpec :
    StringSpec({
        val operations = "shop/automation/operations.ttrm"
        val queries = "shop/queries/blocks.ttrm"
        val files =
            mapOf(
                operations to
                    """
                    package shop.automation
                    model automation

                    def schema block_key { columns: [def column block_id { type: int }] }
                    def schema block_row {
                        description: "One block",
                        columns: [
                            def column state { type: text, description: "Its state" },
                            def column amount { type: { type: decimal, length: 12, precision: 2 } }
                        ]
                    }
                    def schema job { columns: [def column result_code { type: int }, def column job_id { type: text }] }

                    def operation read_block {
                        kind: query, request: block_key, response: block_row, query: block_by_id,
                        description: "Reads one block"
                    }
                    def operation start_release {
                        kind: procedure, connection: shop_erp, procedure: "erp.start_release", write: true,
                        request: block_key, response: job, code: result_code, returns: { 0: done },
                        mode: async, accepted: [7], reference: job_id, completion_timeout: 1 hours,
                        completion: poll, status: read_job, poll_every: 30 seconds
                    }
                    def operation read_job { kind: query, request: job, response: job, query: job_by_id }
                    def operation type_remark { kind: llm, request: block_key, response: job, llm_call: remark_type }
                    def llm_call remark_type { model: "small", prompt: "Type it.", returns: { type: free_text } }
                    """.trimIndent() + "\n",
                queries to
                    """
                    package shop.queries
                    model query

                    def query block_by_id {
                        description: "The state of a block",
                        language: SQL,
                        sourceText: "select state, amount from block where block_id = {block_id}"
                    }
                    def query job_by_id {
                        language: SQL,
                        sourceText: "select result_code, job_id from job where job_id = {job_id}"
                    }
                    """.trimIndent() + "\n",
            )

        fun load(
            all: Map<String, String>,
            yaml: Boolean = false,
        ): Model {
            val root = Files.createTempDirectory("operation-fingerprints")
            for ((rel, content) in all) {
                val p = root.resolve(if (yaml) rel.replace(".ttrm", ".yaml") else rel)
                Files.createDirectories(p.parent)
                Files.writeString(p, if (yaml) CanonicalYaml.write(CanonicalYaml.fromTtr(content, rel)) else content)
            }
            val storage = LocalFsStorage(id = "shop", rootPath = root)
            val source = if (yaml) YamlFileSource("shop", 100, storage) else FileBasedSource("shop", 100, storage)
            return ModelReconciler(ModelDescriptor(id = "d", name = "d")).reconcile(listOf(source.load())).model
        }

        /** [files] with [old], which stands once in [file], written as [new]. */
        fun changed(
            file: String,
            old: String,
            new: String,
        ): Map<String, String> {
            withClue(old) { files.getValue(file).split(old).size shouldBe 2 }
            return files + (file to files.getValue(file).replace(old, new))
        }

        fun operationsOf(m: Model) = (m.schemas.getValue("automation") as AutomationSchema).operations

        fun print(
            m: Model,
            name: String,
        ) = AutomationFingerprints.operation(operationsOf(m).single { it.qname.name == name }, m)

        fun prints(m: Model): Map<String, String> =
            operationsOf(m).map(AutomationOperation::qname).associate { it.name to print(m, it.name) }

        val base = prints(load(files))

        /** The operations whose fingerprint is another one with [all]. */
        fun moved(all: Map<String, String>): Set<String> {
            val now = prints(load(all))
            now.keys shouldBe base.keys
            return now.filter { (name, print) -> print != base[name] }.keys
        }

        "the text of the query it names" {
            moved(changed(queries, "where block_id = {block_id}", "where block_id >= {block_id}")) shouldBe
                setOf("read_block")
        }

        "the columns of its request and its response: each name, type and `optional`, and one more" {
            listOf(
                "def column state {" to "def column status {",
                "length: 12, precision: 2" to "length: 12, precision: 4",
                "length: 12, precision: 2" to "length: 14, precision: 2",
                "state { type: text," to "state { type: text, optional: true,",
                "state { type: text," to "state { type: int,",
                "def column state {" to "def column since { type: date }, def column state {",
            ).forEach { (old, new) ->
                withClue(new) { moved(changed(operations, old, new)) shouldBe setOf("read_block") }
            }
            val asText = changed(operations, "def column block_id { type: int }", "def column block_id { type: text }")
            moved(asText) shouldBe
                setOf("read_block", "start_release", "type_remark")
        }

        "the operation under `status`, and the query that one names" {
            moved(changed(operations, "query: job_by_id }", "query: job_by_id, timeout: 5 seconds }")) shouldBe
                setOf("read_job", "start_release")
            moved(changed(queries, "from job where", "from old_job where")) shouldBe setOf("read_job", "start_release")
        }

        "the body of a web call" {
            val call =
                "    def operation book { kind: http, method: post, url: \"https://bank.example\", body: booking, " +
                    "request: block_key, response: job }\n" +
                    "    def schema booking { columns: [def column amount { type: int }] }\n"
            val with = files + (operations to files.getValue(operations) + call)
            val before = print(load(with), "book")
            val changed = with.getValue(operations).replace("amount { type: int }", "amount { type: text }")
            (print(load(with + (operations to changed)), "book") == before) shouldBe false
        }

        val er = "shop/model/er.ttrm"
        val binding = "shop/model/er2db.ttrm"
        val entities =
            mapOf(
                er to
                    """
                    package shop.model
                    model er

                    def entity block {
                        description: "A block",
                        attributes: [
                            def attribute block_id { type: int, isKey: true },
                            def attribute state { type: text },
                            def attribute amount { type: int },
                            def attribute note { type: text }
                        ]
                    }
                    def entity job {
                        binding: { target: { query: er.query.jobs } },
                        attributes: [def attribute result_code { type: int }, def attribute job_id { type: text }]
                    }
                    def query jobs { language: SQL, sourceText: "select d.result_code, d.job_id from er.entity.done d where d.kept" }
                    def entity done {
                        binding: { target: { query: er.query.done_jobs } },
                        attributes: [
                            def attribute result_code { type: int }, def attribute job_id { type: text },
                            def attribute kept { type: bool }
                        ]
                    }
                    def query done_jobs { language: SQL, sourceText: "select r.* from er.entity.raw r where r.result_code > 0" }
                    def entity raw {
                        attributes: [
                            def attribute result_code { type: int }, def attribute job_id { type: text },
                            def attribute kept { type: bool }, def attribute remark { type: text }
                        ]
                    }
                    """.trimIndent() + "\n",
                binding to
                    """
                    package shop.model
                    model binding

                    def er2db_entity block_map { entity: er.entity.block, target: { table: db.dbo.t_block } }
                    def er2db_attribute block_state { attribute: er.entity.block.state, target: { column: db.dbo.t_block.c_state } }
                    def er2db_attribute block_note { attribute: er.entity.block.note, target: { column: db.dbo.t_block.c_note } }
                    def er2db_entity raw_map { entity: er.entity.raw, target: { table: db.dbo.t_raw } }
                    def er2db_attribute raw_remark { attribute: er.entity.raw.remark, target: { column: db.dbo.t_raw.c_remark } }
                    """.trimIndent() + "\n",
            )
        val whole = files + entities
        val bound = prints(load(whole))

        /** The operations that another fingerprint has, with the project's entities and [old] in [file] written as [new]. */
        fun movedOver(
            file: String,
            old: String,
            new: String,
        ): Set<String> {
            withClue(old) { whole.getValue(file).split(old).size shouldBe 2 }
            val now = prints(load(whole + (file to whole.getValue(file).replace(old, new))))
            return now.filter { (name, print) -> print != bound[name] }.keys
        }

        "what the entities of its query are bound to: the table, and the column of an attribute it names" {
            movedOver(binding, "target: { table: db.dbo.t_block }", "target: { table: db.dbo.t_block_2 }") shouldBe
                setOf("read_block")
            movedOver(binding, "db.dbo.t_block.c_state", "db.dbo.t_block.c_state_2") shouldBe setOf("read_block")
            movedOver(binding, "db.dbo.t_block.c_note", "db.dbo.t_block.c_note_2") shouldBe emptySet()
        }

        "which rows of the table the entity is" {
            val rows = "target: { table: db.dbo.t_block }, whereFilter: { sql: \"kept = 1\" }"
            movedOver(binding, "target: { table: db.dbo.t_block }", rows) shouldBe setOf("read_block")
            val filtered =
                whole + (binding to whole.getValue(binding).replace("target: { table: db.dbo.t_block }", rows))
            val other = filtered + (binding to filtered.getValue(binding).replace("kept = 1", "kept = 2"))
            (print(load(filtered), "read_block") == print(load(other), "read_block")) shouldBe false
        }

        "a saved query that the condition of a binding reads, and what that one reads" {
            fun rows(sql: String) =
                whole.getValue(binding).replace(
                    "target: { table: db.dbo.t_block }",
                    "target: { table: db.dbo.t_block }, whereFilter: { sql: \"$sql\" }",
                )
            val filtered =
                whole + (binding to rows("c_id in (select result_code from obj.query.done_jobs)"))
            val before = print(load(filtered), "read_block")

            fun moves(
                file: String,
                old: String,
                new: String,
            ) = withClue(old) {
                filtered.getValue(file).split(old).size shouldBe 2
                val other = filtered + (file to filtered.getValue(file).replace(old, new))
                (print(load(other), "read_block") == before) shouldBe false
            }
            moves(er, "where r.result_code > 0", "where r.result_code > 1")
            moves(binding, "db.dbo.t_raw.c_remark", "db.dbo.t_raw.c_remark_2")
            // named, and read by nobody here
            movedOver(er, "where r.result_code > 0", "where r.result_code > 1") shouldBe
                setOf("read_job", "start_release")

            val round =
                filtered +
                    (er to filtered.getValue(er).replace("from er.entity.raw r", "from er.entity.block r"))
            shouldThrow<IllegalArgumentException> { print(load(round), "read_block") }.message!! shouldContain
                "queries 'done_jobs' read each other in a circle"
            // what an entity with a fingerprint of its own is taken by is in that one
            val statements = listOf("select state from block")
            ModelReads(load(filtered)).of(statements, setOf("block")) shouldContain "query done_jobs {"
            ModelReads(load(filtered)).of(statements, setOf("block"), apart = setOf("block")) shouldNotContain
                "done_jobs"
        }

        "a new attribute that the query does not name moves nothing; one of an entity read with `*` does" {
            movedOver(
                er,
                "def attribute note { type: text }",
                "def attribute note { type: text }, def attribute more { type: int }",
            ) shouldBe
                emptySet()
            movedOver(
                er,
                "def attribute remark { type: text }",
                "def attribute remark { type: text }, def attribute more { type: int }",
            ) shouldBe
                setOf("read_job", "start_release")
            movedOver(binding, "db.dbo.t_raw.c_remark", "db.dbo.t_raw.c_remark_2") shouldBe
                setOf("read_job", "start_release")
        }

        "a query behind an entity, and one behind an entity of that" {
            movedOver(er, "where d.kept", "where not d.kept") shouldBe setOf("read_job", "start_release")
            movedOver(er, "where r.result_code > 0", "where r.result_code > 1") shouldBe
                setOf("read_job", "start_release")
            movedOver(er, "A block", "One block") shouldBe emptySet()
        }

        "a saved query that is read by its name, as `obj.query.done_jobs`" {
            val named =
                whole + (queries to whole.getValue(queries).replace("from job where", "from obj.query.done_jobs where"))
            val other = named + (er to named.getValue(er).replace("where r.result_code > 0", "where r.result_code > 1"))
            (print(load(named), "read_job") == print(load(other), "read_job")) shouldBe false
        }

        "a saved query in a text of another language counts by its name alone" {
            fun over(language: String) =
                whole +
                    (
                        queries to
                            whole
                                .getValue(queries)
                                .replace(
                                    "language: SQL,\n    sourceText: \"select state",
                                    "language: $language,\n    sourceText: \"select state",
                                ).replace("from block where", "from block, done_jobs where")
                    )

            fun moves(language: String): Boolean {
                val with = over(language)
                with.getValue(queries) shouldContain
                    "language: $language,\n    sourceText: \"select state, amount from block, done"
                val other =
                    with + (er to with.getValue(er).replace("where r.result_code > 0", "where r.result_code > 1"))
                return print(load(with), "read_block") != print(load(other), "read_block")
            }
            moves("DATAFRAME_DSL") shouldBe true
            moves("SQL") shouldBe false
        }

        "a query in another language reads every attribute of its entities, for it need not write `*`" {
            val text = "language: SQL,\n    sourceText: \"select state"
            withClue(text) { whole.getValue(queries).split(text).size shouldBe 2 }
            val dsl =
                whole +
                    (
                        queries to
                            whole
                                .getValue(
                                    queries,
                                ).replace(text, "language: DATAFRAME_DSL,\n    sourceText: \"select state")
                    )
            val other =
                dsl + (binding to dsl.getValue(binding).replace("db.dbo.t_block.c_note", "db.dbo.t_block.c_note_2"))
            (print(load(dsl), "read_block") == print(load(other), "read_block")) shouldBe false
        }

        "queries that read each other are an error with their names, and a column named as an entity is none" {
            val round = whole + (er to whole.getValue(er).replace("from er.entity.raw r", "from er.entity.job r"))
            shouldThrow<IllegalArgumentException> { print(load(round), "read_job") }.message!!.let {
                it shouldContain "'jobs'"
                it shouldContain "'done_jobs'"
            }
            val column = whole + (er to whole.getValue(er).replace("select r.* from", "select r.*, 1 as job from"))
            print(load(column), "read_job")
        }

        "a `join` without a condition takes that of the relation between its entities" {
            val join =
                whole
                    .getValue(
                        queries,
                    ).replace("from block where", "from block join raw on block.state = raw.job_id where")
            val relation =
                "\ndef relation block_raw { from: er.entity.block, to: er.entity.raw, " +
                    "join: [{ from: er.entity.block.block_id, to: er.entity.raw.result_code }] }\n"
            val related = whole + (er to whole.getValue(er) + relation)
            // no statement joins the two
            print(load(related), "read_block") shouldBe bound["read_block"]
            val joined = related + (queries to join)
            val other =
                joined +
                    (er to joined.getValue(er).replace("to: er.entity.raw.result_code }", "to: er.entity.raw.kept }"))
            (print(load(joined), "read_block") == print(load(other), "read_block")) shouldBe false

            // without pairs they come from the foreign keys
            val db = "shop/model/db.ttrm"
            val key = "def fk block_raw_key { from: [db.dbo.t_block.c_raw], to: [db.dbo.t_raw.c_code] }\n"
            val bare = joined + (er to joined.getValue(er).replace(Regex("raw, join: \\[.*]"), "raw"))
            bare.getValue(er) shouldContain "to: er.entity.raw }"
            val keyed = bare + (db to "package shop.model\nmodel db schema dbo\n\n$key")
            val prints =
                listOf(
                    bare,
                    keyed,
                    keyed + (db to keyed.getValue(db).replace("t_block.c_raw", "t_block.c_raw_2")),
                ).map { print(load(it), "read_block") }
            prints.distinct().size shouldBe 3
        }

        /** Whether the operation over [sql] has another fingerprint when [old] in [file] is [new]. */
        fun sees(
            sql: String,
            file: String,
            old: String,
            new: String,
            model: Map<String, String> = whole,
        ): Boolean {
            val text = "select state, amount from block where block_id = {block_id}"
            val query = files.getValue(queries).replace("\"$text\"", "\"\"\"$sql \"\"\"")
            query shouldContain sql
            val with = model + (queries to query)
            withClue(old) { with.getValue(file).split(old).size shouldBe 2 }
            val other = with + (file to with.getValue(file).replace(old, new))
            return print(load(with), "read_block") != print(load(other), "read_block")
        }

        /** Two attributes as they stand one below the other in the entity. */
        fun orderOf(
            one: String,
            two: String,
        ) = "$one,\n        $two"

        "a relation between two entities that are read, whatever stands between them" {
            val relation =
                "\ndef relation block_raw { from: er.entity.block, to: er.entity.raw, " +
                    "join: [{ from: er.entity.block.block_id, to: er.entity.raw.result_code }] }\n"
            val code =
                "def er2db_attribute raw_code { attribute: er.entity.raw.result_code, " +
                    "target: { column: db.dbo.t_raw.c_code } }\n"
            val related =
                whole + (er to whole.getValue(er) + relation) + (binding to whole.getValue(binding) + code)
            listOf(
                "block b join raw r",
                "block b cross join raw r",
                "block b, raw r",
                "raw r, block b",
                "block b, (select job_id, kept from raw) r",
            ).forEach { from ->
                withClue(from) {
                    sees(
                        "select b.state, r.job_id from $from where r.kept",
                        er,
                        "to: er.entity.raw.result_code }",
                        "to: er.entity.raw.remark }",
                        related,
                    ) shouldBe true
                    // the column behind an end of it, which the text does not name
                    val sql = "select b.state, r.job_id from $from where r.kept"
                    sees(sql, binding, "db.dbo.t_raw.c_code", "db.dbo.t_raw.c_code_2", related) shouldBe true
                }
            }
        }

        "a foreign key between two tables that are read, whatever stands between them and however deep they are" {
            val db = "shop/model/db.ttrm"
            val key = "def fk block_raw_key { from: [db.dbo.t_block.c_raw], to: [db.dbo.t_raw.c_code] }\n"
            val behind =
                """
                def query kept_blocks { language: SQL, sourceText: "select b.block_id, b.state from er.entity.block b" }
                def entity kept_block {
                    binding: { target: { query: er.query.kept_blocks } },
                    attributes: [def attribute block_id { type: int }, def attribute state { type: text }]
                }
                def entity old_block {
                    binding: { target: { query: db.query.old_blocks } },
                    attributes: [def attribute block_id { type: int }, def attribute state { type: text }]
                }
                """.trimIndent() + "\n"
            val old =
                "def query old_blocks { language: SQL, " +
                    "sourceText: \"select b.block_id, b.state from T_BLOCK b\" }\n"
            val raw =
                "def er2db_attribute raw_code { attribute: er.entity.raw.result_code, " +
                    "target: { column: db.dbo.t_raw.c_code } }\n"
            val keyed =
                whole + (er to whole.getValue(er) + behind) + (binding to whole.getValue(binding) + raw) +
                    (db to "package shop.model\nmodel db schema dbo\n\n$key$old")
            listOf(
                "block b join raw r",
                "block b cross join raw r",
                "block b, raw r",
                "raw r, block b",
                "kept_block b, raw r",
                "old_block b, raw r",
                "db.dbo.t_block b, raw r",
            ).forEach { from ->
                withClue(from) {
                    val sql = "select r.job_id from $from where r.kept"
                    sees(sql, db, "t_block.c_raw]", "t_block.c_raw_2]", keyed) shouldBe true
                    sees(sql, db, key, "", keyed) shouldBe true
                    // the attribute at its end, which the text does not name
                    sees(sql, binding, "db.dbo.t_raw.c_code", "db.dbo.t_raw.c_code_2", keyed) shouldBe true
                }
            }
            // behind a query every attribute may be the end of the key; behind a table the others are none
            val more = "def attribute more { type: int }, def attribute"
            val kept = "er.query.kept_blocks } },\n    attributes: ["
            val two = "select r.job_id from kept_block b, raw r"
            sees(two, er, kept, "$kept$more x { type: int }, ", keyed) shouldBe true
            sees(two, binding, "t_block.c_note", "t_block.c_note_2", keyed) shouldBe false
            // a key of a table to itself, and one to a table that is not read
            val (column, other) = "t_block.c_raw]" to "t_block.c_raw_2]"
            val own = keyed.getValue(db).replace("to: [db.dbo.t_raw.c_code]", "to: [db.dbo.t_block.c_id]")
            sees("select b.state from block b, old_block o", db, column, other, keyed + (db to own)) shouldBe true
            sees("select b.state from block b", db, column, other, keyed) shouldBe false
        }

        val third =
            """

            def entity third { attributes: [def attribute third_id { type: int }, def attribute x { type: text }] }
            def relation block_raw {
                from: er.entity.block, to: er.entity.raw,
                join: [{ from: er.entity.block.block_id, to: er.entity.raw.result_code }]
            }
            def relation block_third {
                from: er.entity.block, to: er.entity.third,
                join: [{ from: er.entity.block.amount, to: er.entity.third.third_id }]
            }
            """.trimIndent() + "\n"
        val meeting = whole + (er to whole.getValue(er) + third)

        "the key of an entity, whether a text names it or not" {
            val sql = "select state from block"
            sees(sql, er, "block_id { type: int, isKey: true }", "block_id { type: int }") shouldBe true
            sees(sql, er, "amount { type: int }", "amount { type: int, isKey: true }") shouldBe true
        }

        "`optional` of an attribute that counts" {
            val marked =
                whole + (er to whole.getValue(er).replace("note { type: text }", "note { type: text, optional: true }"))
            val change = "note { type: text, optional: true }" to "note { type: text }"
            sees("select state from block where note is null", er, change.first, change.second, marked) shouldBe true
            sees("select state from block", er, change.first, change.second, marked) shouldBe false
            // a recipe's own statement
            val plain = ModelReads(load(whole)).of(listOf("select note from block"), setOf("block"))
            (ModelReads(load(marked)).of(listOf("select note from block"), setOf("block")) == plain) shouldBe false
        }

        "the type and `optional` of a column: behind an attribute that counts, and in a query over tables" {
            val db = "shop/model/db.ttrm"
            val tables =
                """
                package shop.model
                model db schema dbo

                def table t_block {
                    columns: [
                        def column c_state { type: text }, def column c_note { type: text, optional: true },
                        def column block_id { type: int }, def column c_other { type: int }
                    ]
                }
                def view v_raw { columns: [def column c_code { type: int }, def column c_text { type: text }] }
                def query old_blocks { language: SQL, sourceText: "select b.c_note as state from t_block b where b.c_other > 1" }
                def query all_raw { language: SQL, sourceText: "select * from v_raw" }
                """.trimIndent() + "\n"
            val more =
                """

                def entity old_block {
                    binding: { target: { query: db.query.old_blocks } }, attributes: [def attribute state { type: text }]
                }
                def entity old_raw {
                    binding: { target: { query: db.query.all_raw } }, attributes: [def attribute c_code { type: int }]
                }
                """.trimIndent() + "\n"
            val with = whole + (db to tables) + (er to whole.getValue(er) + more)

            fun column(
                sql: String,
                old: String,
                new: String,
            ) = withClue("$sql: $new") { sees(sql, db, old, new, with) }
            val state = "c_state { type: text }"
            val note = "c_note { type: text, optional: true }"
            val other = "c_other { type: int }"
            column("select state from block", state, "c_state { type: int }") shouldBe true
            column("select state from block", state, "c_state { type: text, optional: true }") shouldBe true
            // a key's column that bears the attribute's own name
            column("select state from block", "block_id { type: int }", "block_id { type: text }") shouldBe true
            column("select state from block", note, "c_note { type: text }") shouldBe false
            column("select state from block", other, "c_other { type: text }") shouldBe false
            column("select state from old_block", note, "c_note { type: text }") shouldBe true
            column("select state from old_block", other, "c_other { type: text }") shouldBe true
            column("select state from old_block", state, "c_state { type: int }") shouldBe false
            // a view, read whole: every column, and their order
            val code = "def column c_code { type: int }"
            val text = "def column c_text { type: text }"
            column("select c_code from old_raw", text, "def column c_text { type: int }") shouldBe true
            column("select c_code from old_raw", "$code, $text", "$text, $code") shouldBe true
            // the condition of a binding, which does not name its table
            val bare = "target: { table: db.dbo.t_block }"
            val filtered =
                with +
                    (binding to with.getValue(binding).replace(bare, "$bare, whereFilter: { sql: \"c_other = 1\" }"))
            sees("select state from block", db, other, "c_other { type: text }", filtered) shouldBe true
            sees("select state from block", db, note, "c_note { type: text }", filtered) shouldBe false
            // a text over entities that reads a table by its whole name
            column("select b.c_note from db.dbo.t_block b", note, "c_note { type: text }") shouldBe true
        }

        "a new attribute with the name of an end of a join, on whichever of the entities it is" {
            val remark = "def attribute remark { type: text }"
            val sql = "select b.state, r.job_id, t.x from block b, raw r, third t"

            fun new(name: String) =
                withClue(name) { sees(sql, er, remark, "$remark, def attribute $name { type: int }", meeting) }
            new("amount") shouldBe true
            new("Third_id") shouldBe true
            // the name of a key
            new("block_id") shouldBe true
            new("another") shouldBe false
            // by a foreign key, whose columns are behind attributes of other names
            val keyed =
                whole +
                    (
                        "shop/model/db.ttrm" to
                            "package shop.model\nmodel db schema dbo\n\n" +
                            "def fk block_raw_key { from: [db.dbo.t_block.c_note], to: [db.dbo.t_raw.c_remark] }\n"
                    )
            val kept = "def attribute kept { type: bool }, $remark"
            val two = "select b.state, r.job_id from block b, raw r"
            sees(two, er, kept, "def attribute note { type: int }, $kept", keyed) shouldBe true
            sees(two, er, kept, "def attribute c_note { type: int }, $kept", keyed) shouldBe true
            sees(two, er, kept, "def attribute another { type: int }, $kept", keyed) shouldBe false
        }

        "the order of the attributes, where a text may take them by their place" {
            val amount = "def attribute amount { type: int }"
            val note = "def attribute note { type: text }"

            fun order(sql: String) = withClue(sql) { sees(sql, er, orderOf(amount, note), orderOf(note, amount)) }
            order("select * from block union all select * from raw") shouldBe true
            order("select o.c2 from block as o(c1, c2, c3, c4)") shouldBe true
            order("select amount, note from block") shouldBe false
        }

        "an entity bound twice is an error with its name, and bound twice to the same is none" {
            val again = "def er2db_entity block_again { entity: er.entity.block, target: { table: db.dbo.t_block } }\n"
            val same = whole + (binding to whole.getValue(binding) + again)
            print(load(same), "read_block") shouldBe bound["read_block"]
            val other = same + (binding to whole.getValue(binding) + again.replace("t_block }", "t_block_2 }"))
            shouldThrow<IllegalArgumentException> { print(load(other), "read_block") }.message shouldBe
                "the entity 'block' is bound twice, by 'block_map' and 'block_again'; keep one binding"
        }

        "an attribute bound twice is an error with its name, and bound twice to the same is none" {
            val first =
                "def er2db_attribute again { attribute: er.entity.block.note, " +
                    "target: { column: db.dbo.t_block.c_note } }\n"
            val third = first.replace("again", "once_more")
            val other = first.replace("c_note", "c_note_2")

            fun with(vararg more: String) = load(whole + (binding to whole.getValue(binding) + more.joinToString("")))
            print(with(first), "read_block") shouldBe bound["read_block"]
            listOf(with(other), with(other, third), with(other.replace(" er.", " bank.er."))).forEach { m ->
                shouldThrow<IllegalArgumentException> { print(m, "read_block") }.message shouldBe
                    "the attribute 'block.note' is bound twice, by 'block_note' and 'again'; keep one binding"
                print(m, "read_job") shouldBe bound["read_job"]
            }
        }

        "a binding is found with the package in front of what it names, and without" {
            val db = "shop/model/db.ttrm"
            val tables =
                """
                package shop
                model db schema dbo

                def table T_Block { columns: [def column c_state { type: text }, def column c_raw { type: int }] }
                def table t_raw { columns: [def column c_remark { type: text }, def column c_code { type: int }] }
                def fk block_raw_key { from: [db.dbo.T_Block.c_raw], to: [db.dbo.t_raw.c_code] }
                """.trimIndent() + "\n"
            val relation =
                "def relation block_raw { from: er.entity.block, to: er.entity.raw, " +
                    "join: [{ from: er.entity.block.block_id, to: er.entity.raw.result_code }] }\n"
            val sql = "select b.state, r.job_id from block b, raw r, job j where b.amount = {block_id}"
            val plain =
                whole +
                    (
                        queries to
                            files
                                .getValue(
                                    queries,
                                ).replace("select state, amount from block where block_id = {block_id}", sql)
                    ) +
                    (er to whole.getValue(er).replace("package shop.model", "package shop") + relation) +
                    (
                        binding to
                            whole
                                .getValue(
                                    binding,
                                ).replace("package shop.model", "package shop")
                                .replace("t_block", "T_Block")
                    ) +
                    (db to tables)
            plain.getValue(queries) shouldContain sql

            /** Every reference of the entities and the bindings, or those that [which] finds, with the package in front. */
            fun packaged(which: String) =
                plain.mapValues { (file, text) ->
                    if (file != er && file != binding) {
                        text
                    } else {
                        Regex("(?<=: |\\[)(?=$which)").replace(text, "shop.")
                    }
                }
            for (yaml in listOf(false, true)) {
                val expected = prints(load(plain, yaml))
                listOf("er\\.entity", "er\\.query", "db\\.dbo", "er\\.|db\\.").forEach { which ->
                    withClue("$which, yaml $yaml") {
                        val with = packaged(which)
                        (with == plain) shouldBe false
                        prints(load(with, yaml)) shouldBe expected
                    }
                }
                val full = packaged("er\\.|db\\.")

                fun moves(
                    file: String,
                    old: String,
                    new: String,
                ) = withClue("$old, yaml $yaml") {
                    full.getValue(file).split(old).size shouldBe 2
                    val other = full + (file to full.getValue(file).replace(old, new))
                    (prints(load(other, yaml))["read_block"] == expected["read_block"]) shouldBe false
                }
                moves(binding, "{ table: shop.db.dbo.T_Block }", "{ table: shop.db.dbo.t_raw }")
                moves(binding, "T_Block.c_state", "T_Block.c_raw")
                moves(er, "where d.kept", "where not d.kept")
                moves(db, "c_state { type: text }", "c_state { type: int }")
                moves(db, "from: [db.dbo.T_Block.c_raw]", "from: [db.dbo.T_Block.c_state]")
                moves(er, "from: shop.er.entity.block.block_id", "from: shop.er.entity.block.amount")
            }
            // a column written under another table is that of the entity's own
            val under = plain + (binding to plain.getValue(binding).replace("T_Block.c_state", "t_raw.c_state"))
            val own = under + (db to tables.replace("c_state { type: text }", "c_state { type: int }"))
            (print(load(under), "read_block") == print(load(own), "read_block")) shouldBe false
            // the kind of a table in its name
            val kind = plain + (binding to plain.getValue(binding).replace("db.dbo.", "db.dbo.table."))
            val typed = kind + (db to tables.replace("c_state { type: text }", "c_state { type: int }"))
            (print(load(kind), "read_block") == print(load(typed), "read_block")) shouldBe false
        }

        "of two entities of one name, each in its package, the one that is read has its own binding" {
            val one = "def er2db_entity block_map { entity: er.entity.block, target: { table: db.dbo.t_block } }"
            val own = one.replace("er.entity", "shop.er.entity")
            val text = whole.getValue(binding)
            text shouldContain one
            val other =
                mapOf(
                    "bank/er.ttrm" to
                        "package bank\nmodel er\n\ndef entity block { attributes: [def attribute note { type: text }] }\n",
                    "bank/er2db.ttrm" to
                        "package bank\nmodel binding\n\n" +
                        "def er2db_entity bank_block { entity: bank.er.entity.block, target: { table: db.dbo.b_block } }\n",
                )
            val both =
                whole + other + (er to whole.getValue(er).replace("package shop.model", "package shop")) +
                    (binding to text.replace("package shop.model", "package shop").replace(one, own))
            val m = load(both)
            val held = ModelReads(m).of(listOf("select note from block"), setOf("block"))
            val ofBank =
                "package bank" in
                    both.entries
                        .single { (f, _) ->
                            m.schemas.values
                                .flatMap { it.objects().toList() }
                                .single { it.kind == "entity" && it.qname.name == "block" }
                                .sourceFile
                                .endsWith(f)
                        }.value
            held shouldContain if (ofBank) "db.dbo.b_block" else "db.dbo.t_block"
            held shouldNotContain if (ofBank) "db.dbo.t_block" else "db.dbo.b_block"
        }

        "a binding that writes a package of two parts in front counts like one without" {
            val plain = print(load(whole), "read_block")
            for (name in listOf("er.entity.block,", "er.entity.block.state")) {
                whole.getValue(binding) shouldContain name
                val named = whole + (binding to whole.getValue(binding).replace(name, "shop.model.$name"))
                withClue(name) { print(load(named), "read_block") shouldBe plain }
            }
        }

        "a binding that leads to nothing is an error where the entity is read, with the name to write" {
            fun said(
                old: String,
                new: String,
            ): String? {
                whole.getValue(binding) shouldContain old
                val m = load(whole + (binding to whole.getValue(binding).replace(old, new)))
                return runCatching { print(m, "read_block") }.exceptionOrNull()?.message
            }
            val entity = "the binding 'block_map' does not lead to the entity 'block'; write `er.entity.block`"
            listOf("bank.er.entity.block,", "bank.model.er.entity.block,", "er.entity.Block,").forEach {
                withClue(it) { said("er.entity.block,", it) shouldBe entity }
            }
            listOf("er.entity.block.State", "block.state").forEach {
                withClue(it) {
                    said("er.entity.block.state", it) shouldBe
                        "the binding 'block_state' does not lead to the attribute 'block.state'; " +
                        "write `er.entity.block.state`"
                }
            }
            // one of an entity that nobody reads, and one of nothing that has a name here
            said("er.entity.raw,", "bank.er.entity.raw,") shouldBe null
            said("er.entity.raw,", "er.entity.nothing,") shouldBe null
        }

        "a saved query behind an entity that has a fingerprint of its own is left out" {
            val saved =
                whole + (er to whole.getValue(er).replace("from er.entity.done d", "from obj.query.done_jobs d"))
            val statements = listOf("select job_id from job")
            ModelReads(load(saved)).of(statements, setOf("job")) shouldContain "query done_jobs {"
            ModelReads(load(saved)).of(statements, setOf("job"), apart = setOf("job")) shouldNotContain "done_jobs"
        }

        "a name in any case, in quotes, or in letters that are the same in capitals" {
            val column = "db.dbo.t_block.c_state" to "db.dbo.t_block.c_state_2"
            val table = "target: { table: db.dbo.t_block }" to "target: { table: db.dbo.t_block_2 }"
            listOf(
                "SELECT STATE FROM BLOCK" to column,
                "select [state] from [er].[entity].[block]" to column,
                "select \"State\" from \"er\".\"entity\".\"Block\"" to column,
                "select \u017ftate from block" to column,
                "select state from \"bloc\u212a\"" to table,
            ).forEach { (sql, change) ->
                withClue(sql) { sees(sql, binding, change.first, change.second) shouldBe true }
            }
        }

        "a name that is no plain word" {
            val named = whole + (er to whole.getValue(er).replace("attribute note", "attribute no\u00d7te"))
            val bound = named + (binding to named.getValue(binding).replace("block.note", "block.no\u00d7te"))
            val note = "db.dbo.t_block.c_note"
            sees("select \"NO\u00d7TE\" from block", binding, note, "${note}_2", bound) shouldBe true
            sees("select state from block", binding, note, "${note}_2", bound) shouldBe false
        }

        "a name written with escapes is an error that has the query's name, and a literal written so is none" {
            fun over(sql: String): String {
                val text = "\"select state, amount from block where block_id = {block_id}\""
                withClue(text) { files.getValue(queries).split(text).size shouldBe 2 }
                val query = files.getValue(queries).replace(text, "\"\"\"$sql \"\"\"")
                return print(load(whole + (queries to query)), "read_block")
            }
            over("select U&'\\0073tate' as x from block")
            listOf(
                "select U&\"\\0073tate\" from block",
                "select u&\"!0073tate\" uescape '!' from block",
                "select state from U&\"\\0062lock\"",
            ).forEach {
                withClue(it) {
                    shouldThrow<IllegalArgumentException> { over(it) }.message shouldBe
                        "query 'block_by_id' writes a name with escapes, U&\"…\"; write the name as it is"
                }
            }
        }

        "a recipe's statement counts for the entities it names, and for all of them when it names none" {
            val reads = ModelReads(load(whole))
            reads.of(listOf("select state from block", "select * from others"), setOf("block")) shouldNotContain
                "c_note"
            reads.of(listOf("select * from others"), setOf("block")) shouldContain "c_note"
        }

        "a table that a recipe reads itself: the columns that its statements name, each with its type and `optional`" {
            fun of(
                sql: String,
                column: String = "def column c_state { type: text }",
            ): String {
                val db =
                    "package shop\nmodel db schema dbo\n\ndef table T_Block { columns: [$column, " +
                        "def column c_raw { type: int }] }\n"
                val m = load(whole + ("shop/model/db.ttrm" to db))
                return ModelReads(m).of(listOf(sql), emptySet(), tables = setOf("db.dbo.T_Block"))
            }
            val named = "select b.c_state from T_Block b"
            of(named) shouldBe "columns db.dbo.t_block { c_state: text }"
            of(named, "def column c_state { type: text, optional: true }") shouldBe
                "columns db.dbo.t_block { c_state: text optional }"
            of("select b.* from T_Block b") shouldBe "columns db.dbo.t_block { c_state: text; c_raw: int }"
        }

        "each property of the query that changes what it answers" {
            val head = "language: SQL,\n    sourceText: \"select state"
            listOf(
                "skipSecurity: true, $head",
                "parameters: [{ name: block_id, type: int }], $head",
            ).forEach { withClue(it) { moved(changed(queries, head, it)) shouldBe setOf("read_block") } }
            val with =
                files +
                    (queries to files.getValue(queries).replace(head, "parameters: [{ name: a, type: int }], $head"))
            val other = with + (queries to with.getValue(queries).replace("name: a, type: int", "name: a, type: text"))
            (print(load(with), "read_block") == print(load(other), "read_block")) shouldBe false
        }

        "the dialect of the query" {
            val text = "\"select state, amount from block where block_id = {block_id}\""
            val prints =
                listOf("tsql", "postgres").map { tag ->
                    val query =
                        files
                            .getValue(
                                queries,
                            ).replace(
                                "language: SQL,\n    sourceText: $text",
                                "sourceText: \"\"\"$tag\nselect state from block\n\"\"\"",
                            )
                    query shouldContain tag
                    print(load(files + (queries to query)), "read_block")
                }
            (prints[0] == prints[1]) shouldBe false
        }

        "the type of an attribute it names, and whether an entity is a table or a view" {
            movedOver(er, "state { type: text }", "state { type: int }") shouldBe setOf("read_block")
            movedOver(er, "note { type: text }", "note { type: int }") shouldBe emptySet()
            movedOver(binding, "{ table: db.dbo.t_block }", "{ view: db.dbo.t_block }") shouldBe setOf("read_block")
        }

        "every attribute, where the text reads all or may do so" {
            fun all(sql: String) = sees(sql, binding, "db.dbo.t_block.c_note", "db.dbo.t_block.c_note_2")
            listOf(
                "select * from block",
                "select b./*x*/* from block b",
                "select /*x*/ * /*y*/ from block",
                "select '--' as d, /*x*/ * /*y*/ from block",
                "select '--' as d, */*y*/ from block",
                "select \"a--b\".x, /*x*/ */*y*/ from block",
                "select '/*' as d, b.* from block b",
                "select top 3 * from block",
                "table block",
                "select x.c2 from (table block) as x(c1, c2, c3, c4)",
                "select o.c2 from block as o(c1, c2, c3, c4)",
                "select o.c2 from er.entity.block o (c1, c2, c3, c4)",
                "select o.c2 from \"block\" as \"o\" (c1, c2, c3, c4)",
                "select o.c2 from (block) as o(c1, c2, c3, c4)",
                "select \"o\"\"x\".c2 from block as \"o\"\"x\"(c1, c2, c3, c4)",
                "select [o]]x].c2 from block as [o]]x](c1, c2, c3, c4)",
                "select `o``x`.c2 from block `o``x` (c1, c2, c3, c4)",
                "select o\u0301.c2 from block as o\u0301(c1, c2, c3, c4)",
                "select o\u0301.c2 from block o\u0301 (c1, c2, c3, c4)",
                "select coalesce(*) from block",
                "select coalesce( * ) as x, count(*) as n from block",
                "select state from block tablesample bernoulli(10)",
                "select state from block for system_time as of '2026-01-01'",
                "select b. // all\n * from block b",
                "select top 3 * // b\nfrom block",
                "select state as \"a//b\", /* a */ * /* b */ from block",
                "select b.state from block b natural join raw r",
                "select state from block b pivot (sum(amount) for state in ('a', 'b'))",
            ).forEach { withClue(it) { all(it) shouldBe true } }
            listOf(
                "select count(*) from block",
                "select COUNT ( * ) as n, state from block group by state having count(*) > 1",
                "select 2 * amount from block",
                "select state /* the state */ from block -- all",
                "select state from block where state = '*'",
                "select state from block where (state) in ('a', 'b') and amount > abs(1) or (amount) = 2",
                "select cast(state as varchar(10)) as x, count(state) over (partition by state) from block",
            ).forEach { withClue(it) { all(it) shouldBe false } }
        }

        "not a description, of the query, of a schema, of a column or of the operation" {
            moved(changed(queries, "The state of a block", "What a block is")) shouldBe emptySet()
            moved(changed(operations, "One block", "A block")) shouldBe emptySet()
            moved(changed(operations, "Its state", "The state it is in")) shouldBe emptySet()
            moved(changed(operations, "Reads one block", "Reads a block")) shouldBe emptySet()
        }

        "not an LLM call, which has a fingerprint of its own" {
            moved(changed(operations, "Type it.", "Say its type.")) shouldBe emptySet()
        }

        "not the file or the place a definition stands in" {
            val query = files.getValue(queries)
            val second = query.substring(query.indexOf("def query job_by_id"))
            moved(
                files + (queries to query.replace(second, "")) +
                    ("shop/queries/jobs.ttrm" to "package shop.queries\nmodel query\n\n// The jobs.\n$second"),
            ) shouldBe emptySet()
        }

        "a name that leads to nothing, or to two, is an error that has the name" {
            fun refused(
                all: Map<String, String>,
                name: String,
            ): String = shouldThrow<IllegalArgumentException> { print(load(all), name) }.message!!

            refused(changed(operations, "query: block_by_id", "query: block_by_ids"), "read_block").let {
                it shouldContain "read_block"
                it shouldContain "block_by_ids"
            }
            refused(changed(operations, "response: block_row", "response: block_rows"), "read_block") shouldContain
                "block_rows"
            refused(changed(operations, "status: read_job", "status: read_jobs"), "start_release") shouldContain
                "read_jobs"
            val twice =
                "package shop.other\nmodel er\n\n" +
                    "def query block_by_id { language: SQL, sourceText: \"select 1\" }\n"
            refused(files + ("shop/other/blocks.ttrm" to twice), "read_block") shouldContain "block_by_id"
        }

        "two operations that ask each other for their status are an error, not an endless walk" {
            val all =
                changed(operations, "query: job_by_id }", "query: job_by_id, mode: async, status: start_release }")
            shouldThrow<IllegalArgumentException> { print(load(all), "start_release") }.message!! shouldContain
                "start_release"
        }

        "a schema of the operation's own package comes before one of the same name elsewhere" {
            val other =
                "package shop.other\nmodel automation\n\n" +
                    "def schema block_row { columns: [def column other { type: text }] }\n"
            moved(files + ("shop/other/schemas.ttrm" to other)) shouldBe emptySet()
        }
    })
