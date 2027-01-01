// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.long
import com.github.ajalt.clikt.parameters.types.path
import com.github.ajalt.clikt.parameters.types.restrictTo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration

/** The first version of `automation` that knows `measure`. */
internal const val MEASURES_SINCE = "0.17.0"

/**
 * `ttrp checks`: asks an `automation` service to run the golden cases of what a branch changed, waits for the end and
 * keeps the answer. The cases run in the service, for the steps of a piece are there.
 *
 * Exit 0 every case passed, or the branch changed nothing that is checked · 1 a case failed or was not decided, or a
 * piece has none · 2 nobody knows: the service was not reached, did not allow it, or did not end in time.
 */
class ChecksCommand(
    /** How long to wait before the state is asked for again. */
    private val pause: Duration = Duration.ofSeconds(2),
) : CliktCommand(name = "checks") {
    private val service by option("--service", metavar = "url", help = "the address of the service").required()
    private val slot by option("--slot", metavar = "branch", help = "the branch the service has loaded").required()
    private val pieces by option(
        "--piece",
        metavar = "kind:name",
        help =
            "a piece to check, `workflow:…`, `recipe:…` or `llm_call:…`; as often as needed. " +
                "Without one: what the branch changed",
    ).multiple()
    private val measure by option(
        "--measure",
        metavar = "call=model",
        help =
            "an LLM call to measure beside what the branch changed, and the model that the texts of its golden set " +
                "may be sent to for it; as often as needed, and not with `--piece`",
    ).multiple()
    private val out by option("--out", metavar = "file", help = "where the service's answer is written")
        .path()
        .required()
    private val timeout by option("--timeout", metavar = "seconds", help = "how long to wait for the end (1800)")
        .long()
        .restrictTo(1L..86_400L)
        .default(1800)

    override fun help(context: Context) =
        "Let a service run the golden cases of a branch. The access token is read from the environment variable $TOKEN."

    private val token: String? by lazy { currentContext.readEnvvar(TOKEN)?.trim()?.takeIf { it.isNotEmpty() } }

    override fun run() {
        val base = address()
        pieces.firstOrNull { !PIECE.matches(it) }?.let {
            unknown("`$it` is no piece; write `workflow:<name>`, `recipe:<name>` or `llm_call:<name>`")
        }
        measure.firstOrNull { !MEASURE.matches(it) }?.let {
            unknown("`$it` names no LLM call and its model; write `<call>=<model>`")
        }
        if (measure.isNotEmpty() && pieces.isNotEmpty()) {
            unknown(
                "`--measure` is for a check of what the branch changed, and `--piece` names the pieces itself; " +
                    "name the call with `--piece llm_call:<name>`",
            )
        }
        if (slot == MAIN && pieces.isEmpty() && measure.isEmpty()) {
            unknown(
                "`$MAIN` is what a branch is compared with, so nothing of it differs; name the branch with `--slot`, " +
                    "or with `--piece` or `--measure` what to check of `$MAIN`",
            )
        }
        // A header takes no other character, and the refusal of the library would say the token.
        if (token?.all { it in '!'..'~' } == false) unknown("$TOKEN holds something else than a token")
        if (Files.isDirectory(out)) unknown("$out is a directory; `--out` names a file")
        kept { place() }
        val end = System.nanoTime() + Duration.ofSeconds(timeout).toNanos()
        val http =
            HttpClient
                .newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(left(end))
                .build()
        val (bytes, answer) = answer(http, base, start(http, base, end), end)
        kept { Files.write(out, bytes) }
        echo("the answer of the service is in $out")
        throw ProgramResult(verdict(answer))
    }

    /** Makes sure of the place of the answer before the check begins, for that may take half an hour. */
    private fun place() {
        Files.createDirectories(out.toAbsolutePath().parent)
        // An answer of an earlier check would be taken for this one's.
        Files.deleteIfExists(out)
        Files.createFile(out)
        Files.delete(out)
    }

    private fun kept(action: () -> Unit) =
        try {
            action()
        } catch (e: IOException) {
            unknown("the answer cannot be written to $out (${e::class.simpleName})")
        }

    /** Where the service is. A token goes over no line that others can read. */
    private fun address(): String {
        val uri = runCatching { URI(service) }.getOrNull()
        val isPlain = uri != null && listOf(uri.userInfo, uri.query, uri.fragment).all { it == null }
        if (uri?.host == null || uri.scheme !in setOf("http", "https") || !isPlain) {
            unknown("`--service` is an address such as `https://automation.example.com`")
        }
        if (uri.scheme == "http" && token != null && uri.host !in LOCAL) {
            unknown("the token of $TOKEN is not sent over `http`; give an address with `https`")
        }
        return service.trimEnd('/')
    }

    private fun start(
        http: HttpClient,
        base: String,
        end: Long,
    ): String {
        val body =
            buildJsonObject {
                put("slot", slot)
                if (pieces.isNotEmpty()) putJsonArray("pieces") { pieces.forEach { add(it) } }
                if (measure.isNotEmpty()) {
                    putJsonArray("measure") {
                        for (entry in measure) {
                            addJsonObject {
                                put("llmCall", called(entry))
                                put("model", entry.substringAfter('='))
                            }
                        }
                    }
                }
            }
        val request =
            request("$base/$PATH", end)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("$body"))
                .build()
        val r =
            try {
                http.send(request, HttpResponse.BodyHandlers.ofByteArray())
            } catch (e: IOException) {
                unknown("the service was not reached: ${why(e)}")
            }
        if (r.statusCode() != 202) refused(r)
        val id = (json(r.body())?.get("checkId") as? JsonPrimitive)?.contentOrNull
        if (id == null || !ID.matches(id)) unknown("the service answered no `checkId`")
        echo("check $id has begun")
        return id
    }

    /** Asks for the state until the check is done. That the service is away for a while is no end. */
    private fun answer(
        http: HttpClient,
        base: String,
        id: String,
        end: Long,
    ): Pair<ByteArray, JsonObject> {
        var last = "it is still running"
        while (System.nanoTime() < end) {
            try {
                val request = request("$base/$PATH/$id", end).GET().build()
                val r = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
                if (r.statusCode() in AWAY) {
                    last = "the service answered ${r.statusCode()}"
                } else {
                    if (r.statusCode() != 200) refused(r)
                    val answer = json(r.body()) ?: unknown("the service answered something else than a check")
                    when ((answer["state"] as? JsonPrimitive)?.contentOrNull) {
                        "done" -> return r.body() to answer
                        "running" -> last = "it is still running"
                        else -> unknown("the service answered a check without a state that this command knows")
                    }
                }
            } catch (e: IOException) {
                last = "the service was not reached: ${why(e)}"
            }
            Thread.sleep(minOf(pause, left(end)))
        }
        unknown("the check $id did not end in $timeout seconds; at the last look $last")
    }

    private fun request(
        url: String,
        end: Long,
    ): HttpRequest.Builder =
        HttpRequest
            .newBuilder(URI.create(url))
            .timeout(minOf(ONE_ANSWER, left(end)))
            .header("Accept", "application/json")
            .apply { token?.let { header("Authorization", "Bearer $it") } }

    private fun left(end: Long): Duration = Duration.ofNanos((end - System.nanoTime()).coerceAtLeast(1_000_000))

    private fun json(body: ByteArray): JsonObject? =
        runCatching { Json.parseToJsonElement(body.decodeToString()) as? JsonObject }.getOrNull()

    /** 0 when every case passed or nothing was to be checked, else 1. What an approval would be refused for is said. */
    private fun verdict(answer: JsonObject): Int {
        // What this command cannot read is no empty list: that one says that nothing was to be checked.
        fun list(name: String): JsonArray =
            answer[name] as? JsonArray ?: unknown("the service answered a check without `$name`")

        fun objects(name: String) =
            list(name).map {
                it as? JsonObject ?: unknown("the service answered `$name` that this command cannot read")
            }

        fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
        val bundle =
            answer.text("bundleId")?.takeIf { it.isNotBlank() }
                ?: unknown("the service answered a check without `bundleId`, the bundle it is of")

        fun names(name: String) =
            list(name).map {
                (it as? JsonPrimitive)?.takeIf { piece -> piece.isString }?.content
                    ?: unknown("the service answered `$name` that this command cannot read")
            }
        val cases = objects("cases")
        // A piece that was to be checked and has no case would pass unseen.
        val none = names("withoutCases")
        // Those of them that lack no case; an older service does not tell them apart.
        val notRead = if ("notRead" in answer) names("notRead") else emptyList()
        val scores = objects("scores")
        val asked = pieces + measure.map { "llm_call:${called(it)}" }
        if (listOf(asked, cases, none, notRead, scores).all { it.isEmpty() }) {
            say("nothing to check: no piece and no case of $bundle differs from $MAIN's")
            return 0
        }
        // Neither passed nor failed: something else than the piece ended it, such as its deadline.
        val (open, ended) = cases.partition { it["passed"] is JsonNull }
        val failed = ended.filter { (it["passed"] as? JsonPrimitive)?.booleanOrNull != true }
        for (c in failed) say("FAILED ${c.text("piece")}: ${c.text("case")}")
        for (c in open) {
            say("NOT DECIDED ${c.text("piece")}: ${c.text("case")}: ${c.text("reason") ?: "no reason is given"}")
        }
        val measured = scores.filter { (it["score"] as? JsonPrimitive)?.contentOrNull != null }
        for (s in scores) {
            val call = "llm_call:${s.text("llmCall")}"
            val score = s.text("score")
            val not = "NOT MEASURED $call: ${s.text("reason") ?: "no reason is given"}"
            val by = s.text("checkId")?.let { ", measured by the check $it" }.orEmpty()
            say(if (score == null) not else "$call: $score$by")
        }
        val calls = scores.mapNotNull { it.text("llmCall") }.map { "llm_call:$it" }
        val seen = cases.mapNotNull { it.text("piece") } + calls
        val without = (none + asked.filter { it !in seen }).distinct()
        for (p in without - notRead.toSet()) say("NO CASE $p")
        for (p in notRead) {
            say("NOT READ $p: the service cannot read its bundle; update the service, or build the piece again")
        }
        // Who leaves `--measure` in a pipeline has to see too that the branch is not loaded or not built.
        val onlyMeasured = measure.isNotEmpty() && slot != MAIN && calls.all { it in asked }
        if (onlyMeasured && listOf(cases, none, notRead).all { it.isEmpty() }) {
            say("nothing else to check: no other piece of $bundle differs from $MAIN's")
        } else {
            if (cases.isEmpty() && scores.isEmpty()) say("there was no golden case to run")
            val undecided = if (open.isEmpty()) "" else ", ${open.size} not decided"
            say("${cases.size} cases: ${ended.size - failed.size} passed, ${failed.size} failed$undecided")
        }
        val unchecked = open.isNotEmpty() || without.isNotEmpty() || notRead.isNotEmpty() || measured.size < scores.size
        return if (failed.isEmpty() && !unchecked) 0 else 1
    }

    private fun refused(r: HttpResponse<ByteArray>): Nothing {
        val body = json(r.body())
        // The service has them inside `error`; a proxy before it can have them at the top.
        val error = body?.get("error") as? JsonObject ?: body
        // Why a token was not taken, such as `expired`. Nothing else of `detail` is said.
        val reason = (error?.get("detail") as? JsonObject)?.get("reason")
        val said =
            (listOf("error", "code", "message", "reason").map { error?.get(it) } + reason)
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .distinct()
                .joinToString(" · ")
        val what =
            when (r.statusCode()) {
                401 -> if (token == null) "it asks for a token, and $TOKEN is empty" else "it does not take the token"
                403 -> "it does not allow this"
                in 300..399 -> "it sends elsewhere, and this command does not follow"
                else -> "it refused"
            }
        // An older service refuses the field, and its reason names no version.
        val mayBeOlder = r.statusCode() == 400 && measure.isNotEmpty()
        val since = if (mayBeOlder) "; `--measure` needs `automation` $MEASURES_SINCE or newer" else ""
        unknown("the service answered ${r.statusCode()}: $what" + (if (said.isEmpty()) "" else " ($said)") + since)
    }

    /** The LLM call of an entry of `--measure`. A model's name can have a `=`, a call's cannot. */
    private fun called(entry: String) = entry.substringBefore('=')

    private fun why(e: IOException) = e.message ?: e::class.simpleName ?: "no reason is given"

    private fun say(text: String) = echo(clean(text))

    private fun unknown(message: String): Nothing {
        echo("ttrp checks: ${clean(message)}", err = true)
        throw ProgramResult(2)
    }

    /** What others wrote, on a terminal: without control characters, and never with the token. */
    private fun clean(text: String): String {
        val hidden = token?.let { text.replace(it, "***") } ?: text
        return hidden.map { if (it.isISOControl()) ' ' else it }.joinToString("").take(LONGEST)
    }

    private companion object {
        const val TOKEN = "TTR_AUTOMATION_TOKEN"
        const val PATH = "automation/checks"

        /** The slot of what is served, which a check without `--piece` compares a branch with. */
        const val MAIN = "main"
        const val LONGEST = 1000
        val ONE_ANSWER: Duration = Duration.ofSeconds(60)
        val AWAY = setOf(502, 503, 504)
        val LOCAL = setOf("localhost", "127.0.0.1", "[::1]")
        val PIECE = Regex("(workflow|recipe|llm_call):[^\\s:]+")
        val MEASURE = Regex("[^\\s:=]+=\\S+")
        val ID = Regex("[A-Za-z0-9_-]{1,100}")
    }
}
