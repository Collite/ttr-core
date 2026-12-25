// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.member

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.http.Url
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.ttr.md.resolve.QualifiedName
import org.tatrman.ttr.metadata.members.MemberSource
import org.tatrman.ttr.metadata.members.MemberSourceUnavailable
import java.util.concurrent.atomic.AtomicInteger

/**
 * A [MemberSource] over ttr-designer-server's `ttrm/…` WS protocol (S6-B): `getMemberDomains` →
 * [publishedDomains], `getMembers` (cursor-paged) → [distinctMembers]. Plugged into
 * [org.tatrman.ttr.metadata.members.DegradingMemberCatalog] it reuses the whole S6-A snapshot +
 * GI-19 degradation machinery — the WS transport is the only new piece.
 *
 * The wire `qname` is the domain's qualified ref (`md.Name`); the compiler's resolver keys members by
 * the **simple** domain name (`underlyingDomain(...)` → `Name`), so [publishedDomains] strips to simple
 * and `getMembers` accepts either form (server strips too). Any connection/transport failure surfaces
 * as [MemberSourceUnavailable] so the degradation ladder maps it (hard error at pass start / held
 * snapshot + stale mid-session). Lives in ttrp-cli, not ttr-metadata (whose runtime classpath bans
 * io.ktor). One short-lived WS session per call over a shared client — [close] shuts the client down.
 */
class WsMemberSource internal constructor(
    private val wsUrl: String,
    private val sessionTimeoutMs: Long,
) : MemberSource,
    AutoCloseable {
    constructor(wsUrl: String) : this(wsUrl, SESSION_TIMEOUT_MS)

    private val client =
        HttpClient(CIO) {
            install(WebSockets)
            // The engine's own connect limit is 5 s. The session's limit covers the connect, so this one must never come first.
            engine { endpoint { connectTimeout = 2 * sessionTimeoutMs } }
        }

    /** [wsUrl] as a message may show it: without a user, a password or a query. Null when it is no URL. */
    private val address =
        runCatching { Url(wsUrl) }
            .getOrNull()
            ?.takeIf { SCHEME.containsMatchIn(wsUrl) }
            ?.run { "${protocol.name}://$host:$port$encodedPath" }
    private val json = Json { ignoreUnknownKeys = true }
    private val ids = AtomicInteger()

    private companion object {
        /** Wall-clock ceiling for one member-catalog session (connect + all paged receives). */
        const val SESSION_TIMEOUT_MS = 30_000L

        val SCHEME = Regex("^(ws|http)s?://", RegexOption.IGNORE_CASE)
    }

    override fun publishedDomains(): Set<QualifiedName> =
        session { s ->
            rpc(s, "ttrm/getMemberDomains", null)["domains"]!!
                .jsonArray
                .map {
                    it.jsonObject["qname"]!!
                        .jsonPrimitive.content
                        .substringAfterLast('.')
                }.toSet()
        }

    override fun distinctMembers(domain: QualifiedName): List<String> =
        session { s ->
            val out = mutableListOf<String>()
            var cursor: String? = null
            do {
                val params =
                    buildJsonObject {
                        put("domain", domain)
                        cursor?.let { put("cursor", it) }
                    }
                val res = rpc(s, "ttrm/getMembers", params)
                out += res["members"]!!.jsonArray.map { it.jsonPrimitive.content }
                cursor = (res["nextCursor"] as? JsonPrimitive)?.let { if (it.isString) it.content else null }
            } while (cursor != null)
            out
        }

    override fun close() = client.close()

    /** Open one WS session, run [block], return its value; any failure ⇒ [MemberSourceUnavailable]. */
    private fun <T> session(block: suspend (DefaultClientWebSocketSession) -> T): T =
        try {
            runBlocking {
                // T-C1: bound the whole session (connect + every `rpc` receive) so a server that accepts
                // the socket but never answers — a wedged pod, a half-open TCP, or an id-mismatch spin —
                // fails the compile with MemberSourceUnavailable (→ the GI-19 ladder) instead of hanging
                // `ttrp build --connected` forever with no timeout anywhere.
                withTimeout(sessionTimeoutMs) {
                    var captured: T? = null
                    client.webSocket(wsUrl) { captured = block(this) }
                    @Suppress("UNCHECKED_CAST")
                    captured as T
                }
            }
        } catch (e: Exception) {
            // Of an address that is no URL the engine's reason repeats the whole text, and that may hold a password.
            val why =
                address?.let { "member catalog unreachable at $it: ${e.message ?: e.javaClass.simpleName}" }
                    ?: "the address of the member catalog is no URL of the form `ws://<host>:<port>/<path>`"
            throw MemberSourceUnavailable(why, e)
        }

    private suspend fun rpc(
        session: DefaultClientWebSocketSession,
        method: String,
        params: JsonObject?,
    ): JsonObject {
        val id = ids.incrementAndGet()
        val req =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                if (params != null) put("params", params)
            }
        session.send(Frame.Text(json.encodeToString(JsonObject.serializer(), req)))
        while (true) {
            val frame = session.incoming.receive()
            if (frame !is Frame.Text) continue
            val obj = json.parseToJsonElement(frame.readText()).jsonObject
            if (obj["id"]?.jsonPrimitive?.intOrNull != id) continue // skip notifications / other ids
            obj["error"]?.let { throw MemberSourceUnavailable("$method failed: $it") }
            return obj["result"]!!.jsonObject
        }
    }
}
