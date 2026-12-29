// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import org.tatrman.ttr.metadata.world.AutomationFingerprints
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

        fun load(all: Map<String, String>): Model {
            val root = Files.createTempDirectory("operation-fingerprints")
            for ((rel, content) in all) {
                val p = root.resolve(rel)
                Files.createDirectories(p.parent)
                Files.writeString(p, content)
            }
            val source = FileBasedSource("shop", 100, LocalFsStorage(id = "shop", rootPath = root))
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

            // without pairs they come from the foreign keys and the columns behind the attributes, named or not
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
                    keyed + (binding to keyed.getValue(binding).replace("t_block.c_note", "t_block.c_note_2")),
                ).map { print(load(it), "read_block") }
            prints.distinct().size shouldBe 4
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
