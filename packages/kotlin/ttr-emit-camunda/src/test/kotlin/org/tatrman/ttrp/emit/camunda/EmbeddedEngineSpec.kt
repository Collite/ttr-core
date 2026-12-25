// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.camunda

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

/** The processes of workflows on the engine that runs inside the automation service. */
class EmbeddedEngineSpec :
    StringSpec({
        val engine by lazy { WorkflowEngine() }
        afterSpec { engine.close() }

        fun files(
            texts: WorkflowTexts,
            vararg names: String,
        ): Map<String, String> = names.associate { texts.process(it).run { key to file } }

        fun Map<String, String>.key(name: String) = keys.single { it.startsWith("wf_${name}_") }

        /** One block: the branch its type takes, and what the condition on the route comes to. */
        fun block(
            case: String,
            release: String,
        ): List<String> {
            val files = files(WorkflowTexts.hero, "release_blocked_order", "format_release")
            return engine.run(
                files,
                answers = mapOf("by_type" to "branch $case", "if_1" to "branch $release"),
                called = mapOf("answer" to files.key("format_release")),
            )
        }
        val formatted =
            listOf("answer/outcome", "answer/message", "answer/ttr_return_1: done", "ttr_return_1: done")

        "a workflow that releases a block: the decision, the write, and the shared last step" {
            block("case_1", "then").dropLast(1) shouldBe
                listOf("block", "by_type", "comment", "route", "reason", "if_1", "release") + formatted
        }

        "a workflow that keeps a block: no write" {
            block("case_2", "else").dropLast(1) shouldBe
                listOf("block", "by_type", "payment", "route", "reason", "if_1") + formatted
        }

        "a workflow that hands a block over to a person: no write" {
            block("case_3", "else").dropLast(1) shouldBe
                listOf("block", "by_type", "stock", "route", "reason", "if_1") + formatted
        }

        "a value without a case goes on after the switch" {
            block("else", "else").dropLast(1) shouldBe listOf("block", "by_type", "route", "reason", "if_1") + formatted
        }

        "a workflow over a whole order: every block one after another, a failed one too, and then the read" {
            val files = files(WorkflowTexts.hero, "release_order", "release_blocked_order", "format_release")

            fun round(
                n: Int,
                case: String,
                vararg write: String,
            ): List<String> {
                val at = "per_block[$n]/released/"
                val before = listOf("block", "by_type", case, "route", "reason", "if_1", *write)
                return (before + formatted).map { at + it } + "per_block[$n]/per_block__done: done"
            }
            val trace =
                engine.run(
                    files,
                    answers =
                        mapOf(
                            "per_block[0]/released/by_type" to "branch case_1",
                            "per_block[0]/released/if_1" to "branch then",
                            "per_block[1]/released/block" to "failed",
                            "per_block[2]/released/by_type" to "branch case_3",
                            "per_block[2]/released/if_1" to "branch else",
                        ),
                    sets = mapOf("per_block" to 3),
                    called =
                        mapOf(
                            "released" to files.key("release_blocked_order"),
                            "answer" to files.key("format_release"),
                        ),
                )
            trace.dropLast(1) shouldBe
                listOf("blocks") + round(0, "comment", "release") +
                listOf(
                    "per_block[1]/released/block",
                    "per_block[1]/released/block__failed: step 'block'",
                    "per_block[1]/released__failed: step 'released'",
                ) + round(2, "stock") +
                listOf("per_block__close", "left", "blocks_left", "outcome", "ttr_return_1: done")
            // the engine holds outcomes, branches, the deadline and a round's place, and its own loop variables
            trace.last().removePrefix("variables: ").split(", ").filterNot {
                it.matches(Regex("ttr_(deadline|item|.+_outcome|.+_branch)"))
            } shouldBe listOf("loopCounter", "nrOfActiveInstances", "nrOfCompletedInstances", "nrOfInstances")
        }

        "a loop whose rounds all fail is a failed step, and one without a round goes on" {
            val files = files(WorkflowTexts.hero, "release_order", "release_blocked_order")
            val called = mapOf("released" to files.key("release_blocked_order"))
            engine
                .run(
                    files,
                    answers =
                        mapOf("per_block[0]/released/block" to "failed", "per_block[1]/released/block" to "failed"),
                    sets = mapOf("per_block" to 2),
                    called = called,
                ).dropLast(1)
                .takeLast(2) shouldBe listOf("per_block__close", "per_block__failed: step 'per_block'")
            engine.run(files, sets = mapOf("per_block" to 0), called = called).take(3) shouldBe
                listOf("blocks", "per_block__close", "left")
        }

        "a loop without steps has its rounds and goes on" {
            val step = "        released := do release_blocked_order(order: request.order, block: block.block_id)\n"
            val empty = Change("hartland/workflows/release_order.ttrp", step, "")
            val process = WorkflowTexts.hero.process("release_order", empty)
            validateBpmn(process.file)
            engine.run(mapOf(process.key to process.file), sets = mapOf("per_block" to 2)).take(5) shouldBe
                listOf(
                    "blocks",
                    "per_block[0]/per_block__done: done",
                    "per_block[1]/per_block__done: done",
                    "per_block__close",
                    "left",
                )
        }

        "a step that fails, also one that chooses a branch, and a write that needs an approval end the run" {
            val files = files(WorkflowTexts.hero, "release_blocked_order")
            engine.run(files, answers = mapOf("block" to "failed")).dropLast(1) shouldBe
                listOf("block", "block__failed: step 'block'")
            engine.run(files, answers = mapOf("by_type" to "failed")).dropLast(1) shouldBe
                listOf("block", "by_type", "by_type__failed: step 'by_type'")
            engine
                .run(
                    files,
                    answers = mapOf("by_type" to "branch case_1", "if_1" to "branch then", "release" to "end"),
                ).dropLast(1)
                .takeLast(2) shouldBe listOf("release", "ttr_end: done")
        }

        "a workflow with several ends says which one it came to" {
            val files = files(WorkflowTexts.acme, "ship_parcel", "label_parcel")

            fun ends(vararg answers: Pair<String, String>) =
                engine
                    .run(files, mapOf(*answers), called = mapOf("labelled" to files.key("label_parcel")))
                    .dropLast(1)
                    .last()
            ends("if_1" to "branch then") shouldBe "ttr_fail_1: fail 'ttr_fail_1'"
            ends("if_1" to "branch else", "by_outcome" to "branch case_2") shouldBe "ttr_return_1: done"
            ends("if_1" to "branch else", "by_outcome" to "branch else") shouldBe "ttr_fail_2: fail 'ttr_fail_2'"
            ends("if_1" to "branch else", "by_outcome" to "branch case_1") shouldBe "ttr_return_2: done"
            ends("if_1" to "branch else", "labelled/booked" to "failed") shouldBe "labelled__failed: step 'labelled'"
        }

        "a call that waits holds no job until its completion, which the step after the wait takes" {
            val files = files(WorkflowTexts.acme, "label_parcel")
            engine.run(files, answers = mapOf("label" to "wait")).dropLast(1) shouldBe
                listOf(
                    "label",
                    "label: label__wait",
                    "label: completion taken",
                    "label__done",
                    "booked",
                    "outcome",
                    "ttr_return_1: done",
                )
            engine
                .run(files, answers = mapOf("label" to "wait", "label completed" to "failed"))
                .dropLast(1)
                .takeLast(2) shouldBe listOf("label__done", "label__failed: step 'label'")
            engine.run(files, answers = mapOf("label" to "failed")).dropLast(1) shouldBe
                listOf("label", "label__failed: step 'label'")
        }

        "a completion that comes before the wait finds nothing, and is taken when it is delivered again" {
            val files = files(WorkflowTexts.acme, "label_parcel")
            engine.run(files, answers = mapOf("label" to "wait"), completion = "early").dropLast(1) shouldBe
                listOf(
                    "label",
                    "label: nothing waits",
                    "label: label__wait",
                    "label: completion taken",
                    "label__done",
                    "booked",
                    "outcome",
                    "ttr_return_1: done",
                )
        }

        "a call that waits in a loop inside a loop, and a round that fails by its own word" {
            val files = files(WorkflowTexts.acme, "ship_order")
            val trace =
                engine.run(
                    files,
                    answers =
                        mapOf(
                            "for_each_1[0]/if_1" to "branch then",
                            "for_each_1[1]/if_1" to "branch else",
                            "for_each_1[1]/again[0]/label" to "wait",
                        ),
                    sets = mapOf("for_each_1" to 2, "for_each_1[1]/again" to 1),
                )
            trace.dropLast(1) shouldBe
                listOf(
                    "parcels",
                    "for_each_1[0]/if_1",
                    "for_each_1[0]/ttr_fail_1: fail 'ttr_fail_1'",
                    "for_each_1[1]/if_1",
                    "for_each_1[1]/booked",
                    "for_each_1[1]/same",
                    "for_each_1[1]/again[0]/label",
                    "for_each_1[1]/again[0]/label: label__wait",
                    "for_each_1[1]/again[0]/label: completion taken",
                    "for_each_1[1]/again[0]/label__done",
                    "for_each_1[1]/again[0]/again__done: done",
                    "for_each_1[1]/again__close",
                    "for_each_1[1]/for_each_1__done: done",
                    "for_each_1__close",
                    "count",
                    "ttr_return_1: done",
                )
        }

        "the deadline ends the run wherever it is, with everything it runs" {
            val files = files(WorkflowTexts.hero, "release_order", "release_blocked_order")
            val trace =
                engine.run(
                    files,
                    sets = mapOf("per_block" to 3),
                    called = mapOf("released" to files.key("release_blocked_order")),
                    stopAt = "per_block[0]/released/block",
                )
            // the run's own timer, and the later one of the workflow it runs; none of the loop's body
            trace.dropLast(1) shouldBe
                listOf(
                    "blocks",
                    "per_block[0]/released/block",
                    "timer of ${files.key("release_order")}: exclusive=false, in 60 min",
                    "timer of ${files.key("release_blocked_order")}: exclusive=false, in 120 min",
                    "ttr_too_late: deadline ''",
                )
        }
    })
