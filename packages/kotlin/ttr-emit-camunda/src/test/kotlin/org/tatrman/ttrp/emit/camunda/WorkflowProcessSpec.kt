// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.camunda

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttrp.emit.spi.TtrEmitPlugin
import org.tatrman.ttrp.emit.spi.WorkflowEmitRequest
import org.tatrman.ttrp.emit.spi.WorkflowNode
import org.w3c.dom.Element
import java.nio.file.Files
import java.security.MessageDigest
import java.util.ServiceLoader
import javax.xml.parsers.DocumentBuilderFactory

private const val ENGINE = "http://camunda.org/schema/1.0/bpmn"

/**
 * What a generated process and the service that runs it agree on (binding 1), read in the golden files line by line: a
 * process, a step, what follows a step, branches, the deadline, a loop, another workflow, a call that waits, the ends.
 */
class WorkflowProcessSpec :
    StringSpec({
        val projects = listOf(WorkflowTexts.hero, WorkflowTexts.acme)
        val names = projects.flatMap { it.names }

        // ---- the files ----

        for (project in projects) {
            for (name in project.names) {
                "$name: its file is the reviewed one, valid BPMN, and the same bytes each time" {
                    val process = project.process(name)
                    val text = process.file
                    process.path shouldBe "bpmn/$name.bpmn"
                    if (System.getProperty("updateGolden") == "true") {
                        Files.createDirectories(WorkflowTexts.goldens)
                        Files.writeString(WorkflowTexts.goldens.resolve("$name.bpmn"), text)
                    }
                    text shouldBe WorkflowTexts.golden(name)
                    validateBpmn(text, "camunda-workflow.xsd")
                    project.file(name) shouldBe text
                }
            }
        }

        "the plugin runs workflows and nothing else, and no world names it" {
            val plugin =
                ServiceLoader.load(TtrEmitPlugin::class.java).single { it.targetId == "workflow_engine" }
            plugin.supportsWorkflows shouldBe true
            plugin.supportsRecipes shouldBe false
            shouldThrow<UnsupportedOperationException> { plugin.executorTypeManifest() }
            shouldThrow<UnsupportedOperationException> {
                ProcessEngineEmitPlugin().emitWorkflow(WorkflowEmitRequest("w", "wf_w_0", emptyList()))
            }
        }

        "a name that would be two elements of the file is refused" {
            fun file(second: String): String {
                val steps = listOf(WorkflowNode.Task("a", waits = true), WorkflowNode.Task(second))
                return WorkflowTexts.emit(
                    WorkflowEmitRequest("w", "wf_w_0", steps + WorkflowNode.Return("ttr_return_1")),
                )
            }
            file("b")
            shouldThrow<IllegalArgumentException> { file("a__done") }.message shouldBe
                "the workflow w would have two elements a__done"
        }

        // ---- the key ----

        val acme = WorkflowTexts.acme
        val shipping = "acme/automation/shipping.ttrm"
        val label = "acme/workflows/label_parcel.ttrp"
        val renamed = Change(label, "booked := call", "posted := call")
        val sync =
            Change(
                shipping,
                "    mode: async, accepted: [7], reference: job_no, completion_timeout: 1 hours,\n" +
                    "    completion: poll, status: read_job, poll_every: 30 seconds\n",
                "    timeout: 30 seconds\n",
            )

        "the key has the name of the workflow and the start of a hash over the file with zeros in its place" {
            for (project in projects) {
                for (name in project.names) {
                    val process = project.process(name)
                    process.key shouldMatch Regex("wf_${name}_[0-9a-f]{12}")
                    Bpmn(process.file).processes.first().id shouldBe process.key
                    val digits = process.key.takeLast(12)
                    val unnamed = process.file.replace("wf_${name}_$digits", "wf_${name}_" + "0".repeat(12))
                    val hash = MessageDigest.getInstance("SHA-256").digest(unnamed.toByteArray())
                    digits shouldBe hash.joinToString("") { "%02x".format(it) }.take(12)
                }
            }
        }

        "the key moves exactly when the file does: a step's name, an operation's mode, a loop's body" {
            val slower = Change(shipping, "poll_every: 30 seconds", "poll_every: 60 seconds")
            val value = Change(label, "\"no label\"", "\"nothing\"")
            val remark = Change(label, "// The printer answers later", "// A printer answers later")

            fun moved(
                name: String,
                change: Change,
            ) = acme.process(name, change).key != acme.process(name).key
            moved("label_parcel", renamed) shouldBe true
            moved("label_parcel", sync) shouldBe true
            moved("ship_order", sync) shouldBe true
            // the manifest has these, and the process does not
            for (change in listOf(slower, value, remark)) {
                moved("label_parcel", change) shouldBe false
                acme.file("label_parcel", change) shouldBe acme.file("label_parcel")
            }
        }

        "a file does not change with the workflow it runs, whose own key does" {
            acme.process("label_parcel", renamed).key shouldNotBe acme.process("label_parcel").key
            acme.file("ship_parcel", renamed) shouldBe acme.file("ship_parcel")

            val step = "    let message := coalesce("
            val format = Change("hartland/workflows/format_release.ttrp", step, "    let more := \"\"\n$step")
            val hero = WorkflowTexts.hero
            hero.process("format_release", format).key shouldNotBe hero.process("format_release").key
            hero.file("release_blocked_order", format) shouldBe hero.file("release_blocked_order")
        }

        "one key is one file: a call that waits and one that does not have other shapes and other keys" {
            val file = acme.file("label_parcel", sync)
            for (word in listOf("receiveTask", "__wait", "__done", "ttr_done", "'wait'")) file shouldNotContain word
        }

        // ---- the binding, line by line ----

        val files = names.associateWith { lazy { Bpmn(WorkflowTexts.golden(it)) } }

        fun f(name: String) = files.getValue(name).value

        fun all() = names.map(::f)

        "process: one for the workflow and one for each loop, by its key" {
            f("ship_order").processes.map { it.id.replace(Regex("_[0-9a-f]{12}"), "_#") } shouldContainExactly
                listOf("wf_ship_order_#", "wf_ship_order_#__for_each_1", "wf_ship_order_#__again")
            f("ship_parcel").processes.size shouldBe 1
            for (file in all()) {
                for (p in file.processes) {
                    p.getAttribute("isExecutable") shouldBe "true"
                    p.engine("historyTimeToLive") shouldBe "P30D"
                }
            }
        }

        "process: no id is twice in a file, and each is a step's, or begins with ttr_ or a step and two underscores" {
            val steps =
                mapOf(
                    "format_release" to setOf("outcome", "message"),
                    "release_blocked_order" to
                        setOf(
                            "block",
                            "by_type",
                            "comment",
                            "payment",
                            "stock",
                            "route",
                            "reason",
                            "if_1",
                            "release",
                            "answer",
                        ),
                    "release_order" to setOf("blocks", "per_block", "released", "left", "blocks_left", "outcome"),
                    "label_parcel" to setOf("label", "booked", "outcome"),
                    "ship_parcel" to setOf("if_1", "labelled", "zásilka", "by_outcome", "outcome"),
                    "ship_order" to setOf("parcels", "for_each_1", "if_1", "booked", "same", "again", "label", "count"),
                )
            for (name in names) {
                val ids = f(name).elements.map { it.id }.filter { it.isNotEmpty() }
                ids.distinct().size shouldBe ids.size
                val own = ids.filterNot { it.startsWith("wf_") || it.startsWith("ttr_") || "__" in it }
                own shouldContainExactlyInAnyOrder steps.getValue(name)
                ids.filter { "__" in it && !it.startsWith("wf_") }.forEach {
                    steps.getValue(name).contains(it.substringBefore("__")) shouldBe true
                }
            }
        }

        "instance: both call activities hand the business key on" {
            val calls = all().flatMap { it.all("callActivity") }
            calls.size shouldBe 6
            for (c in calls) {
                c.inExtensions("in").single().getAttribute("businessKey") shouldBe "\${execution.processBusinessKey}"
            }
        }

        "a step: a job of its own that asks the one delegate" {
            val tasks = all().flatMap { it.all("serviceTask") }
            tasks.shouldNotBeEmpty()
            for (t in tasks) {
                t.engine("asyncBefore") shouldBe "true"
                t.engine("delegateExpression") shouldBe "\${ttrStep}"
            }
            for (step in listOf("block", "comment", "by_type", "if_1", "route", "release")) {
                f("release_blocked_order")[step].localName shouldBe "serviceTask"
            }
        }

        "after a step: failed, ended, else the next one" {
            val file = f("release_blocked_order")
            file.next("block") shouldBe "block__gate"
            file["block__gate"].localName shouldBe "exclusiveGateway"
            file.ways("block__gate") shouldContainExactly
                listOf(
                    "\${ttr_block_outcome == 'failed'}" to "block__failed",
                    "\${ttr_block_outcome == 'end'}" to "ttr_end",
                    null to "by_type",
                )
            // without exception, and the failed end names the step
            for (one in all()) {
                for (gate in one.all("exclusiveGateway")) {
                    val step = gate.id.substringBefore("__")
                    withClue(gate.id) {
                        one.ways(gate.id).take(2).map { it.first } shouldContainExactly
                            listOf("\${ttr_${step}_outcome == 'failed'}", "\${ttr_${step}_outcome == 'end'}")
                        one.ways(gate.id)[0].second shouldBe "${step}__failed"
                        one[one.ways(gate.id)[1].second].listener() shouldBe "\${ttrRuns.done(execution)}"
                        one["${step}__failed"].listener() shouldBe "\${ttrRuns.end(execution, 'step', '$step')}"
                        one.ways(gate.id).count { it.first == null } shouldBe 1
                    }
                }
                val performed = one.all("serviceTask") + one.all("callActivity")
                val steps = performed.map { it.id }.filterNot { "__" in it }
                steps.map { "${it}__gate" } shouldContainExactlyInAnyOrder
                    one.all("exclusiveGateway").map { it.id }.filterNot { it.endsWith("__done_gate") }
            }
        }

        "if and switch: a way for each branch by its name, and the last one or the step after without a condition" {
            f("release_blocked_order").ways("by_type__gate").drop(2) shouldContainExactly
                listOf(
                    "\${ttr_by_type_branch == 'case_1'}" to "comment",
                    "\${ttr_by_type_branch == 'case_2'}" to "payment",
                    "\${ttr_by_type_branch == 'case_3'}" to "stock",
                    null to "route",
                )
            // a branch leads on to the step after the switch
            f("release_blocked_order").ways("comment__gate").last() shouldBe (null to "route")
            f("release_blocked_order").ways("if_1__gate").drop(2) shouldContainExactly
                listOf("\${ttr_if_1_branch == 'then'}" to "release", null to "answer")
            // an empty branch, one with an end of its own, and an `else` that is written
            f("ship_parcel").ways("by_outcome__gate").drop(2) shouldContainExactly
                listOf(
                    "\${ttr_by_outcome_branch == 'case_1'}" to "ttr_return_2",
                    "\${ttr_by_outcome_branch == 'case_2'}" to "outcome",
                    null to "ttr_fail_2",
                )
            f("ship_parcel").ways("outcome__gate").last() shouldBe (null to "ttr_return_1")
            f("ship_order").ways("if_1__gate").drop(2) shouldContainExactly
                listOf("\${ttr_if_1_branch == 'then'}" to "ttr_fail_1", null to "booked")
        }

        "the deadline: a timer on all steps of a workflow that ends them, and none on a loop's body" {
            for (file in all()) {
                val main = file.processes.first()
                val steps = main.children("subProcess").single()
                steps.id shouldBe "ttr_steps"
                main.children("serviceTask").shouldBeEmpty()
                main.children("callActivity").shouldBeEmpty()
                val timer = main.children("boundaryEvent").single()
                timer.getAttribute("attachedToRef") shouldBe "ttr_steps"
                timer.getAttribute("cancelActivity") shouldBe "true"
                val definition = timer.children("timerEventDefinition").single()
                definition.engine("exclusive") shouldBe "false"
                definition.children("timeDuration").single().textContent shouldBe "\${ttr_deadline}"
                file[file.next(timer.id)].listener() shouldBe "\${ttrRuns.end(execution, 'deadline', '')}"
                for (body in file.processes.drop(1)) {
                    body.children("subProcess").shouldBeEmpty()
                    body.children("boundaryEvent").shouldBeEmpty()
                }
            }
        }

        "for each: a round is a process of this file, one after another, and a step closes the loop" {
            val file = f("release_order")
            val loop = file["per_block"]
            loop.localName shouldBe "callActivity"
            loop.getAttribute("calledElement") shouldBe file.processes[1].id
            loop.getAttribute("calledElement") shouldBe "${file.processes[0].id}__per_block"
            loop.engine("variableMappingDelegateExpression") shouldBe "\${ttrRound}"
            val rounds = loop.children("multiInstanceLoopCharacteristics").single()
            rounds.getAttribute("isSequential") shouldBe "true"
            rounds.engine("collection") shouldBe "\${ttrSets.of(execution)}"
            rounds.engine("elementVariable") shouldBe "ttr_item"
            file.next("per_block") shouldBe "per_block__close"
            file["per_block__close"].localName shouldBe "serviceTask"
            file.next("per_block__close") shouldBe "per_block__gate"
            // a round that comes to its end is done
            file.next("per_block__start") shouldBe "released"
            file.ways("released__gate").last() shouldBe (null to "per_block__done")
            file["per_block__done"].listener() shouldBe "\${ttrRuns.done(execution)}"
        }

        "do: the service is asked which process, and the file names no other workflow" {
            val file = f("release_blocked_order")
            file["answer"].getAttribute("calledElement") shouldBe "\${ttrRuns.called(execution)}"
            file["answer"].engine("variableMappingDelegateExpression") shouldBe "\${ttrRound}"
            file["answer"].children("multiInstanceLoopCharacteristics").shouldBeEmpty()
            file.next("answer") shouldBe "answer__gate"
            file.text shouldNotContain "format_release"
            f("ship_parcel").text shouldNotContain "label_parcel"
        }

        "a call that waits: it sends, waits for the message, and takes the outcome in a job of its own" {
            val file = f("label_parcel")
            val message = file.all("message").single()
            message.id shouldBe "ttr_done"
            message.getAttribute("name") shouldBe "ttr_done"
            file.ways("label__gate").drop(2) shouldContainExactly
                listOf("\${ttr_label_outcome == 'wait'}" to "label__wait", null to "booked")
            file["label__wait"].localName shouldBe "receiveTask"
            file["label__wait"].getAttribute("messageRef") shouldBe "ttr_done"
            file.next("label__wait") shouldBe "label__done"
            file["label__done"].localName shouldBe "serviceTask"
            file["label__done"].engine("asyncBefore") shouldBe "true"
            file.next("label__done") shouldBe "label__done_gate"
            file.ways("label__done_gate") shouldContainExactly
                listOf(
                    "\${ttr_label_outcome == 'failed'}" to "label__failed",
                    "\${ttr_label_outcome == 'end'}" to "ttr_end",
                    null to "booked",
                )
            // inside a loop inside a loop too
            f("ship_order")["label__wait"].localName shouldBe "receiveTask"
        }

        "a call that does not wait has nothing of it" {
            for (name in names - listOf("label_parcel", "ship_order")) {
                f(name).all("message").shouldBeEmpty()
                f(name).all("receiveTask").shouldBeEmpty()
                f(name).text shouldNotContain "'wait'"
            }
            f("label_parcel").ways("booked__gate").size shouldBe 3
        }

        "the ends: each return and each fail is one of its own, in the order of the text" {
            val file = f("ship_parcel")
            file.ways("if_1__gate")[2].second shouldBe "ttr_fail_1"
            file.all("endEvent").associate { it.id to it.listener() }.filterKeys { it.startsWith("ttr_") } shouldBe
                mapOf(
                    "ttr_return_1" to "\${ttrRuns.done(execution)}",
                    "ttr_return_2" to "\${ttrRuns.done(execution)}",
                    "ttr_fail_1" to "\${ttrRuns.end(execution, 'fail', 'ttr_fail_1')}",
                    "ttr_fail_2" to "\${ttrRuns.end(execution, 'fail', 'ttr_fail_2')}",
                    "ttr_end" to "\${ttrRuns.done(execution)}",
                    "ttr_too_late" to "\${ttrRuns.end(execution, 'deadline', '')}",
                    "ttr_finish" to null,
                )
            for (e in all().flatMap { it.all("executionListener", ENGINE) }) e.getAttribute("event") shouldBe "start"
        }

        "the service provides four names, and the file sets one variable" {
            val expression = Regex("\\$\\{([^}]*)}")
            val texts = all().flatMap { expression.findAll(it.text).map { m -> m.groupValues[1] } }.toSet()
            texts
                .map {
                    it
                        .substringBefore(
                            '.',
                        ).substringBefore(' ')
                }.filterNot { it.startsWith("ttr_") }
                .toSet() shouldBe
                setOf("ttrStep", "ttrRuns", "ttrSets", "ttrRound", "execution")
            all()
                .flatMap { it.elements }
                .map {
                    it.engine(
                        "elementVariable",
                    )
                }.filter { it.isNotEmpty() }
                .toSet() shouldBe
                setOf("ttr_item")
        }
    })

/** A generated file, read as a tree. */
private class Bpmn(
    val text: String,
) {
    private val root: Element =
        DocumentBuilderFactory
            .newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(text.byteInputStream())
            .documentElement

    val elements: List<Element> = all("*", "*")
    val processes: List<Element> get() = root.children("process")

    fun all(
        name: String,
        namespace: String = BPMN,
    ): List<Element> =
        root.getElementsByTagNameNS(namespace, name).let { l ->
            List(l.length) { l.item(it) as Element }
        }

    operator fun get(id: String): Element = elements.single { it.id == id }

    /** Where the one way out of [id] leads. */
    fun next(id: String): String =
        all("sequenceFlow").single { it.getAttribute("sourceRef") == id }.getAttribute("targetRef")

    /** The ways out of a gateway in their order: the condition, null for the default one, and the target. */
    fun ways(id: String): List<Pair<String?, String>> {
        val default = this[id].getAttribute("default")
        return all("sequenceFlow").filter { it.getAttribute("sourceRef") == id }.map { f ->
            val condition = f.children("conditionExpression").singleOrNull()?.textContent
            check((condition == null) == (f.id == default)) { "${f.id} has a condition, or is the default, not both" }
            condition to f.getAttribute("targetRef")
        }
    }
}

private val Element.id: String get() = getAttribute("id")

private fun Element.engine(name: String): String = getAttributeNS(ENGINE, name)

private fun Element.children(name: String): List<Element> =
    List(childNodes.length) { childNodes.item(it) }.filterIsInstance<Element>().filter { it.localName == name }

private fun Element.inExtensions(name: String): List<Element> =
    children("extensionElements").flatMap { it.children(name) }

private fun Element.listener(): String? = inExtensions("executionListener").singleOrNull()?.getAttribute("expression")
