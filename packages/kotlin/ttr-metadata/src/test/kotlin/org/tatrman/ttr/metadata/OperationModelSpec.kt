// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.model.AutomationDuration
import org.tatrman.ttr.metadata.model.AutomationListItem
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.CallRetry
import org.tatrman.ttr.metadata.model.GrantObject
import org.tatrman.ttr.metadata.model.GrantWho
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttr.metadata.model.LlmReturns
import org.tatrman.ttr.metadata.model.OperationAsync
import org.tatrman.ttr.metadata.model.OperationHttp
import org.tatrman.ttr.metadata.model.OperationReturn
import org.tatrman.ttr.metadata.model.WorkflowRunAs
import org.tatrman.ttr.metadata.model.World
import org.tatrman.ttr.metadata.model.WorldSchema
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.reconcile.ReconciliationResult
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import org.tatrman.ttr.metadata.source.YamlFileSource
import org.tatrman.ttr.metadata.world.AutomationFingerprints
import org.tatrman.ttr.yaml.CanonicalYaml
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Grammar 0.23 — operations, LLM calls, lists and the world's workflow members as loaded, and their fingerprints. */
class OperationModelSpec :
    StringSpec({
        fun load(vararg files: Pair<String, String>): ReconciliationResult {
            val root = Files.createTempDirectory("operations")
            for ((rel, content) in files) {
                val p = root.resolve(rel)
                Files.createDirectories(p.parent)
                Files.writeString(p, content)
            }
            val storage = LocalFsStorage(id = "au", rootPath = root)
            val yaml = files.all { it.first.endsWith(".yaml") }
            val source = if (yaml) YamlFileSource("au", 100, storage) else FileBasedSource("au", 100, storage)
            return ModelReconciler(ModelDescriptor(id = "d", name = "d"))
                .reconcile(listOf(source.load()))
        }

        fun ReconciliationResult.automation() = model.schemas.getValue("automation") as AutomationSchema

        fun ReconciliationResult.world(): World =
            (model.schemas.getValue("world") as WorldSchema).worlds.values.single()

        fun AutomationSchema.operation(name: String) = byName("operation", name) as AutomationOperation

        fun AutomationSchema.llm(name: String) = byName("llm_call", name) as AutomationLlmCall

        val texts = locate("packages/kotlin/ttr-semantics/src/test/resources/automation/operations")
        val model = Files.readString(texts.resolve("model.ttrm"))
        val world = Files.readString(texts.resolve("world.ttrm"))
        val query = "acme/queries/q.ttrm" to Files.readString(texts.resolve("query.ttrm"))

        fun project(
            m: String = model,
            w: String = world,
        ) = load("acme/automation/m.ttrm" to m, "acme/worlds/w.ttrm" to w, query)

        fun String.swap(
            old: String,
            new: String,
        ): String {
            split(old).size shouldBe 2
            return replace(old, new)
        }

        "operations load with their typed contract, and the project loads without an error" {
            val r = project()
            r.errors shouldBe emptyList()
            val release = r.automation().operation("release_block")
            release.operationKind shouldBe "procedure"
            release.write shouldBe true
            release.connection shouldBe "acme_erp"
            release.procedure shouldBe "erp.release_block"
            release.request shouldBe "block_in"
            release.response shouldBe "block_out"
            release.idempotency shouldBe "action_id"
            release.code shouldBe "result_code"
            release.onError shouldBe "refused"
            release.returns shouldBe
                mapOf("0" to OperationReturn.Done, "1" to OperationReturn.Refused("already released"))
            release.timeout shouldBe AutomationDuration(30.0, "seconds")
            release.retry shouldBe CallRetry.Sends(3)
            release.async.shouldBeNull()
            release.http.shouldBeNull()
            val read = r.automation().operation("read_block")
            read.query shouldBe "block_type"
            read.retry shouldBe CallRetry.None
            // a golem that does not say so is a read; a procedure that does not say it says nothing
            r.automation().operation("ask_catalog").write shouldBe false
            r.automation().operation("ask_catalog").agent shouldBe "catalog"
            r.automation().operation("ask_catalog").question shouldBe
                "What is known about block {block_id}, and about {block_id} alone?"
            r.automation().operation("type_remark").llmCall shouldBe "remark_type"
            r.automation().operation("book_transfer").http shouldBe
                OperationHttp(
                    "post",
                    "https://bank.acme.example/transfers",
                    mapOf("accept" to "application/json"),
                    "block_in",
                    "TTR_CONN_BANK",
                )
            r.automation().operation("book_transfer").async shouldBe
                OperationAsync(
                    accepted = listOf("202"),
                    reference = "job_id",
                    completion = "poll",
                    completionTimeout = AutomationDuration(2.0, "hours"),
                    status = "read_block",
                    pollEvery = AutomationDuration(30.0, "seconds"),
                )
            r
                .automation()
                .operation("start_job")
                .async
                ?.completionClient shouldBe "camunda"
            val silent = project(model.swap("\"erp.release_block\", write: true", "\"erp.release_block\""))
            silent
                .automation()
                .operation("release_block")
                .write
                .shouldBeNull()
        }

        "an LLM call and its lists load with their typed contract" {
            val au = project().automation()
            val call = au.llm("remark_type")
            call.model shouldBe "typing-small"
            call.prompt shouldBe "Type the remark {remark}."
            call.params shouldBe mapOf("remark" to "text")
            call.returns shouldBe
                LlmReturns(
                    rows = false,
                    fields =
                        mapOf(
                            "type" to LlmFieldClass.ClosedList("remark_types"),
                            "reply" to LlmFieldClass.TemplateList("replies"),
                            "reason" to LlmFieldClass.FreeText,
                        ),
                )
            au.llm("many_replies").returns?.rows shouldBe true
            au.closedLists.single().items shouldContainExactly
                listOf(AutomationListItem("complaint", "complains"), AutomationListItem("question", "asks"))
            au.templateLists.single().items shouldContainExactly
                listOf(
                    AutomationListItem("new_date", "offers a date", mapOf("day" to "date")),
                    AutomationListItem("sorry", "apologises"),
                )
        }

        "clients, deployments and grants of the workflow generation load apart from those of programs" {
            val w = project().world()
            val camunda = w.client("camunda")!!
            camunda.keycloakClient shouldBe "camunda"
            camunda.delivery shouldBe "callback"
            camunda.callbackFormat shouldBe "camunda7_message"
            camunda.callbackAddresses shouldContainExactly listOf("https://camunda.acme.example/engine-rest")
            camunda.callbackCredential shouldBe "TTR_CONN_CAMUNDA"
            camunda.callbackMessage shouldBe "ttr_result"
            camunda.correlateBy shouldBe "business_key"
            camunda.mayImpersonate shouldBe true
            camunda.userRoles shouldBe listOf("ops")
            val batch = w.client("night_batch")!!
            batch.mayImpersonate shouldBe false
            batch.userRoles.shouldBeNull()

            w.deployments shouldBe emptyList()
            w.grants shouldBe emptyList()
            val release = w.workflowDeployment("release_order")!!
            release.workflow shouldBe "release_order"
            release.runAs shouldBe WorkflowRunAs.Identity("decider")
            release.userGatesWrites shouldBe true
            release.target shouldBe "engine"
            release.deadline shouldBe AutomationDuration(10.0, "minutes")
            release.review shouldBe mapOf("released" to "sample_released")
            val mine = w.workflowDeployment("my_orders")!!
            mine.runAs shouldBe WorkflowRunAs.OnBehalfOf
            mine.target.shouldBeNull()
            mine.userGatesWrites shouldBe false
            mine.enabled shouldBe true
            w.workflowGrants.map { listOf(it.who, it.on, it.name, it.runAs) } shouldContainExactly
                listOf(
                    listOf(
                        GrantWho.Role("ops"),
                        GrantObject.WORKFLOW,
                        "release_order",
                        WorkflowRunAs.Identity("decider"),
                    ),
                    listOf(GrantWho.Anyone, GrantObject.RECIPE, null, WorkflowRunAs.Author),
                )
        }

        "a grant is as each of the four values of a deployment's run_as" {
            listOf(
                "identity.decider" to WorkflowRunAs.Identity("decider"),
                "author" to WorkflowRunAs.Author,
                "on_behalf_of" to WorkflowRunAs.OnBehalfOf,
                "caller" to WorkflowRunAs.Caller,
            ).forEach { (written, runAs) ->
                val r =
                    project(
                        w =
                            world
                                .swap(
                                    "workflow: release_order, as: identity.decider",
                                    "workflow: release_order, as: $written",
                                ).swap("recipe: *, as: author", "recipe: *, as: $written"),
                    )
                r.errors shouldBe emptyList()
                r.world().workflowGrants.map { it.runAs } shouldContainExactly listOf(runAs, runAs)
            }
        }

        "a deployment of a recipe has the recipe in a field of its own" {
            val r = project(w = world.swap("workflow: my_orders, run_as", "recipe: release_stock_block, run_as"))
            r.errors shouldBe emptyList()
            val d = r.world().workflowDeployment("my_orders")!!
            d.recipe shouldBe "release_stock_block"
            d.workflow.shouldBeNull()
            r
                .world()
                .workflowDeployment("release_order")!!
                .recipe
                .shouldBeNull()
        }

        listOf(
            "workflow: my_orders, recipe: release_stock_block, run_as",
            "workflow: \"my_orders\", recipe: release_stock_block, run_as",
            "workflow: my_orders, recipe: *, run_as",
            "recipe: *, run_as",
            "run_as",
        ).forEach { written ->
            "a deployment of `$written` is dropped with a load error" {
                val r = project(w = world.swap("workflow: my_orders, run_as", written))
                r.world().workflowDeployments.map { it.qname.name } shouldContainExactly listOf("release_order")
                r.errors.count { it.message.startsWith("ttr/automation-deployment-dropped") } shouldBe 1
            }
        }

        "a deployment of nothing is told that it may name a workflow or a recipe" {
            val r = project(w = world.swap("workflow: my_orders, run_as", "run_as"))
            r.errors.map { it.message }.single { it.startsWith("ttr/automation-deployment-dropped") } shouldBe
                "ttr/automation-deployment-dropped: deployment 'my_orders' has neither `workflow:` nor `recipe:` — not loaded"
        }

        // What narrows a client, a run or a grant never reads as absent.
        listOf(
            Triple("a client with a malformed may_impersonate", "may_impersonate: true", "may_impersonate: \"no\""),
            Triple("a client with a malformed user_roles", "user_roles: [role.ops]", "user_roles: [ops]"),
            Triple("a client with no user_roles in its list", "user_roles: [role.ops]", "user_roles: []"),
            Triple("a client without a realm name", "keycloak_client: \"camunda\", ", ""),
            Triple("a client with a malformed address", "[\"https://camunda.acme.example/engine-rest\"]", "[camunda]"),
        ).forEach { (name, old, new) ->
            "$name is dropped with a load error" {
                val r = project(w = world.swap(old, new))
                r.world().clients.map { it.qname.name } shouldContainExactly listOf("night_batch")
                r.errors.count { it.message.startsWith("ttr/automation-client-dropped") } shouldBe 1
            }
        }

        listOf(
            Triple("a deployment with a malformed run_as", "run_as: identity.decider", "run_as: somebody"),
            Triple("a deployment with an unknown user rule", "user: gates_writes", "user: anyone"),
            Triple("a deployment with a user beside no identity", "run_as: identity.decider", "run_as: caller"),
            Triple("a deployment with a malformed deadline", "deadline: 10 minutes", "deadline: soon"),
            Triple("a deployment with a non-boolean flag", "enabled: true", "enabled: \"false\""),
            Triple("a deployment with a malformed review", "released: sample_released", "released: 1"),
        ).forEach { (name, old, new) ->
            "$name is dropped with a load error" {
                val r = project(w = world.swap(old, new))
                r.world().workflowDeployments.map { it.qname.name } shouldContainExactly listOf("my_orders")
                r.errors.count { it.message.startsWith("ttr/automation-deployment-dropped") } shouldBe 1
            }
        }

        listOf("recipe: *, workflow: x", "recipe: *, program: x", "recipe: \"some\"").forEach { written ->
            "a grant on `$written` is dropped with a load error" {
                val r = project(w = world.swap("recipe: *", written))
                r.world().workflowGrants.size shouldBe 1
                r.world().grants shouldBe emptyList()
                r.errors.count { it.message.startsWith("ttr/automation-grant-dropped") } shouldBe 1
            }
        }

        "a grant or a deployment of a program never reads as one of a workflow" {
            val r =
                project(
                    w =
                        world
                            .swap("recipe: *", "program: *")
                            .swap(
                                "workflow: my_orders, run_as: on_behalf_of",
                                "program: p, target: engine, run_as: caller",
                            ),
                )
            r.world().workflowGrants.size shouldBe 1
            r.world().workflowDeployments.size shouldBe 1
            r.world().removed.map { "${it.keyword} ${it.name} ${it.key}" } shouldContainExactly
                listOf("deployment my_orders program", "grant #2 program")
        }

        "an operation's fingerprint covers every property, and not the order they are written in" {
            val whole = project().model
            val base = project().automation()
            for (o in base.operations) {
                val print = AutomationFingerprints.operation(o, whole)
                for (i in o.properties.indices) {
                    val without = o.copy(properties = o.properties.filterIndexed { j, _ -> j != i })
                    AutomationFingerprints.operation(without, whole) shouldNotBe print
                }
                AutomationFingerprints.operation(o.copy(properties = o.properties.reversed()), whole) shouldBe print
            }
            val print = AutomationFingerprints.operation(base.operation("release_block"), whole)
            listOf(
                "\"erp.release_block\"" to "\"erp.release_block_2\"",
                "1: refused \"already released\"" to "2: refused \"already released\"",
                "refused \"already released\"" to "refused \"released before\"",
                "timeout: 30 seconds, retry: 3" to "timeout: 30 seconds, retry: 4",
            ).forEach { (old, new) ->
                val changed = project(model.swap(old, new)).automation().operation("release_block")
                AutomationFingerprints.operation(changed, whole) shouldNotBe print
            }
            // moving the text moves nothing
            val moved = project("// a line above\n$model").automation().operation("release_block")
            AutomationFingerprints.operation(moved, whole) shouldBe print
        }

        "an LLM call's fingerprint covers its properties and every item of every list it names" {
            fun prints(m: String = model): List<String> =
                project(m).automation().let { au ->
                    listOf("remark_type", "many_replies").map { AutomationFingerprints.llmCall(au.llm(it), au) }
                }
            val base = prints()
            // one item's description, in a list only the first call names
            prints(model.swap("\"asks\"", "\"asks something\"")).let {
                it[0] shouldNotBe base[0]
                it[1] shouldBe base[1]
            }
            // one template's parameter, in a list both name
            prints(model.swap("day: date", "day: text")).let {
                it[0] shouldNotBe base[0]
                it[1] shouldNotBe base[1]
            }
            prints(
                model.swap("sorry: { description: \"apologises\" }", "sorry: { description: \"regrets\" }"),
            )[1] shouldNotBe
                base[1]
            prints(model.swap("Type the remark {remark}.", "Type {remark}."))[0] shouldNotBe base[0]
            prints(model.swap("params: { remark: text }", "params: { remark: text, day: date }"))[0] shouldNotBe base[0]
            val au = project().automation()
            shouldThrow<IllegalArgumentException> {
                AutomationFingerprints.llmCall(au.llm("remark_type"), AutomationSchema())
            }.message shouldContain "names no closed_list 'remark_types'"
        }

        "both forms of one model load to the same objects and the same fingerprints" {
            // What the fixture's operations name and the fixture does not have.
            val schemas =
                listOf(
                    "release_block_in",
                    "release_block_out",
                    "block_type_in",
                    "block_type_out",
                    "question_in",
                    "answer_out",
                    "remark_in",
                    "remark_out",
                    "transfer_in",
                    "transfer_out",
                )
            val named =
                "package acme.automation\nmodel automation\n\n" +
                    schemas.joinToString("") { "def schema $it { columns: [def column id { type: int }] }\n" } +
                    "def operation transfer_status { kind: query, request: transfer_in, response: transfer_out, " +
                    "query: order_block_type }\n"
            val namedQuery =
                "package acme.queries\nmodel query\n\n" +
                    "def query order_block_type { language: SQL, sourceText: \"select 1\" }\n"

            fun yamlOf(text: String) = CanonicalYaml.write(CanonicalYaml.fromTtr(text, "named.ttrm"))

            fun loaded(ext: String): List<String> {
                val fixtures = locate("tests/conformance/fixtures")
                val r =
                    load(
                        "acme/automation/m.$ext" to
                            Files.readString(fixtures.resolve("126-automation-operations.$ext")),
                        "acme/worlds/w.$ext" to Files.readString(fixtures.resolve("127-automation-clients.$ext")),
                        "acme/automation/named.$ext" to if (ext == "yaml") yamlOf(named) else named,
                        "acme/queries/named.$ext" to if (ext == "yaml") yamlOf(namedQuery) else namedQuery,
                    )
                val au = r.automation()
                return au.operations.map { AutomationFingerprints.operation(it, r.model) } +
                    au.operations.map { "${it.agent} ${it.question}" } +
                    au.llmCalls.map { AutomationFingerprints.llmCall(it, au) } +
                    r.world().clients.map { c ->
                        listOf(c.keycloakClient, c.delivery, c.callbackAddresses, c.userRoles).joinToString()
                    } +
                    r.world().workflowDeployments.map { d ->
                        listOf(d.workflow, d.recipe, d.runAs, d.target, d.review, d.deadline).joinToString()
                    } + r.world().workflowGrants.map { g -> listOf(g.who, g.on, g.name, g.runAs).joinToString() }
            }
            val ttrm = loaded("ttrm")
            ttrm.size shouldBe 23
            loaded("yaml") shouldContainExactly ttrm
        }
        "the release of a blocked order: both forms are twins, load clean, and are the contract as written" {
            val hero = locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/hero")
            val names = listOf("automation/operations", "queries/order_block", "worlds/hero")
            for (name in names) {
                val text = Files.readString(hero.resolve("hartland/$name.ttrm"))
                val written = CanonicalYaml.write(CanonicalYaml.fromTtr(text, "$name.ttrm"))
                val twin = hero.resolve("hartland/$name.yaml")
                if (System.getProperty("updateGolden") == "true") Files.writeString(twin, written)
                Files.readString(twin) shouldBe written
                CanonicalYaml.read(written, "$name.yaml").value shouldBe CanonicalYaml.fromTtr(text).value
            }

            fun loaded(ext: String) =
                load(
                    *names
                        .map {
                            "hartland/$it.$ext" to
                                Files.readString(
                                    hero.resolve("hartland/$it.$ext"),
                                )
                        }.toTypedArray(),
                )
            for (r in listOf("ttrm", "yaml").map(::loaded)) {
                r.errors shouldBe emptyList()
                val au = r.automation()
                val release = au.operation("release_order_block")
                release.idempotency shouldBe "action_id"
                release.code shouldBe "result_code"
                release.write shouldBe true
                release.returns.keys shouldContainExactly setOf("0", "1", "2")
                au.operation("read_order_block").query shouldBe "order_block_type"
                au.llm(au.operation("type_order_remark").llmCall!!).returns!!.fields shouldBe
                    mapOf("remark_type" to LlmFieldClass.ClosedList("order_remark_types"))
                val w = r.world()
                w.clients.single().callbackFormat shouldBe "camunda7_message"
                w.workflowDeployment("release_blocked_order")!!.userGatesWrites shouldBe true
                w.workflowGrants.single().name shouldBe "release_blocked_order"
            }

            fun prints(r: ReconciliationResult) =
                r.automation().let { au ->
                    au.operations.map { AutomationFingerprints.operation(it, r.model) } +
                        au.llmCalls.map { AutomationFingerprints.llmCall(it, au) }
                }
            prints(loaded("yaml")) shouldBe prints(loaded("ttrm"))
        }
    })

private fun locate(rel: String): Path {
    var dir: Path? = Paths.get("").toAbsolutePath()
    while (dir != null) {
        val candidate = dir.resolve(rel)
        if (Files.isDirectory(candidate)) return candidate
        dir = dir.parent
    }
    error("could not locate $rel")
}
