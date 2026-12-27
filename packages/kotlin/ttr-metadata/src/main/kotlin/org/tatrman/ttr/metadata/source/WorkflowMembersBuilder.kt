// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.source

import org.tatrman.ttr.metadata.model.GrantObject
import org.tatrman.ttr.metadata.model.RunAsRef
import org.tatrman.ttr.metadata.model.WorkflowDeployment
import org.tatrman.ttr.metadata.model.WorkflowGrant
import org.tatrman.ttr.metadata.model.WorkflowRunAs
import org.tatrman.ttr.metadata.model.WorldClient
import org.tatrman.ttr.metadata.source.AutomationBuilder.bool
import org.tatrman.ttr.metadata.source.AutomationBuilder.duration
import org.tatrman.ttr.metadata.source.AutomationBuilder.text
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.parser.model.SourceLocation
import org.tatrman.ttr.parser.model.TargetReferenceValue
import org.tatrman.ttr.parser.model.WorldAutoMember
import org.tatrman.ttr.parser.model.WorldDef

/**
 * Grammar 0.23 — a world's clients, and its deployments and grants of the workflow generation. Everything here loads
 * FAIL-CLOSED: a member that cannot be read whole is dropped with a load error, for each of them decides who may do what.
 */
internal object WorkflowMembersBuilder {
    private val FLAGS = listOf("dry_run", "enabled")

    /** Whether a grant or a deployment names a workflow or a recipe; the others are [AutomationBuilder]'s. */
    fun owns(m: WorldAutoMember): Boolean = m.body["workflow"] != null || m.body["recipe"] != null

    fun clients(
        def: WorldDef,
        pkg: String,
        sourceFile: String,
        dropped: (SourceLocation, String) -> Unit,
    ): List<WorldClient> =
        def.clients.mapNotNull { m ->
            val name = m.name ?: return@mapNotNull null
            val b = m.body
            val realm = (b["keycloak_client"] as? AutoValue.Str)?.raw?.takeIf { it.isNotBlank() }
            val delivery = text(b["delivery"])?.takeIf { it == "poll" || it == "callback" }
            val impersonate = if (b["may_impersonate"] == null) false else bool(b["may_impersonate"])
            val roles = AutomationBuilder.roleNames(b["user_roles"])?.takeIf { it.isNotEmpty() }
            val addresses =
                (b["callback_addresses"] as? AutoValue.ListV)?.items?.map { (it as? AutoValue.Str)?.raw }
            val problem =
                when {
                    realm == null -> "keycloak_client"
                    delivery == null -> "delivery"
                    impersonate == null -> "may_impersonate"
                    b["user_roles"] != null && roles == null -> "user_roles"
                    b["callback_addresses"] != null && (addresses == null || null in addresses) -> "callback_addresses"
                    else -> null
                }
            if (problem != null) {
                dropped(
                    m.source,
                    "ttr/automation-client-dropped: client '$name' has a missing or malformed `$problem:` — not loaded",
                )
                return@mapNotNull null
            }
            val q = FileBasedSource.qname("world", def.name, name, pkg)
            WorldClient(
                FileBasedSource.idFor("client", q),
                q,
                b.description ?: "",
                b.descriptionLocalized.toLocalizedText(),
                b.tags,
                sourceFile,
                keycloakClient = realm!!,
                delivery = delivery!!,
                callbackFormat = text(b["callback_format"]),
                callbackAddresses = addresses.orEmpty().filterNotNull(),
                callbackCredential = text(b["callback_credential"]),
                callbackMessage = text(b["callback_message"]),
                correlateBy = text(b["correlate_by"]),
                mayImpersonate = impersonate!!,
                userRoles = roles,
                properties = b.entries.map { it.key to it.value },
                sourceLocation = m.source,
            )
        }

    fun grants(
        def: WorldDef,
        pkg: String,
        sourceFile: String,
        dropped: (SourceLocation, String) -> Unit,
    ): List<WorkflowGrant> =
        def.grants.mapIndexedNotNull { i, g ->
            if (!owns(g)) return@mapIndexedNotNull null
            val b = g.body
            // exactly one object: a second one, or the removed `program:`, leaves unsaid what is granted
            val key = listOf("workflow", "recipe", "program").filter { b[it] != null }.singleOrNull()
            val written = key?.let { b[it] }
            val any = written is AutoValue.Star || (written as? AutoValue.Str)?.raw == "*"
            val name = (written as? AutoValue.Id)?.ref?.path
            val who = AutomationBuilder.grantWho(b["who"])
            val runAs = runAs(b["as"])
            if (who == null || runAs == null || (!any && name == null)) {
                dropped(
                    g.source,
                    "ttr/automation-grant-dropped: world '${def.name}' grant #${i + 1} needs a readable `who:`, one " +
                        "of `workflow:` and `recipe:`, and `as:` — not loaded (a grant never widens)",
                )
                return@mapIndexedNotNull null
            }
            val q = FileBasedSource.qname("world", def.name, "grant#${i + 1}", pkg)
            WorkflowGrant(
                FileBasedSource.idFor("grant", q),
                q,
                b.description ?: "",
                b.descriptionLocalized.toLocalizedText(),
                b.tags,
                sourceFile,
                who = who,
                on = if (key == "workflow") GrantObject.WORKFLOW else GrantObject.RECIPE,
                name = name,
                runAs = runAs,
                sourceLocation = g.source,
            )
        }

    fun deployments(
        def: WorldDef,
        pkg: String,
        sourceFile: String,
        dropped: (SourceLocation, String) -> Unit,
    ): List<WorkflowDeployment> =
        def.deployments.mapNotNull { d ->
            val name = d.name ?: return@mapNotNull null
            if (!owns(d)) return@mapNotNull null
            val b = d.body
            // exactly one object, as for a grant
            val key = listOf("workflow", "recipe").filter { b[it] != null }.singleOrNull()
            val deployed = key?.let { (b[it] as? AutoValue.Id)?.ref?.path }
            val runAs = runAs(b["run_as"])
            val target = (b.target as? TargetReferenceValue)?.ref?.path
            val deadline = duration(b["deadline"])
            val gates = text(b["user"]) == "gates_writes"
            val review =
                (b["review"] as? AutoValue.Obj)?.entries?.map { e ->
                    e.key to (e.value as? AutoValue.Id)?.ref?.path?.removePrefix("parameter.")
                }
            val badFlags = FLAGS.filter { b[it] != null && b[it] !is AutoValue.Bool }
            val problem =
                when {
                    badFlags.isNotEmpty() -> "has non-boolean ${badFlags.joinToString { "`$it:`" }}"
                    deployed == null -> "needs one readable `workflow:` or `recipe:`"
                    runAs == null -> "has a missing or malformed `run_as:`"
                    b.target != null && target == null -> "has a malformed `target:`"
                    b["user"] != null && (!gates || runAs !is WorkflowRunAs.Identity) ->
                        "has a `user:` that is not `gates_writes` beside a named identity"
                    b["deadline"] != null && deadline == null -> "has a malformed `deadline:`"
                    b["review"] != null && (review == null || review.any { it.second == null }) ->
                        "has a malformed `review:`"
                    else -> null
                }
            if (problem != null) {
                dropped(d.source, "ttr/automation-deployment-dropped: deployment '$name' $problem — not loaded")
                return@mapNotNull null
            }
            val q = FileBasedSource.qname("world", def.name, name, pkg)
            WorkflowDeployment(
                FileBasedSource.idFor("deployment", q),
                q,
                b.description ?: "",
                b.descriptionLocalized.toLocalizedText(),
                b.tags,
                sourceFile,
                workflow = deployed.takeIf { key == "workflow" },
                recipe = deployed.takeIf { key == "recipe" },
                runAs = runAs!!,
                target = target,
                userGatesWrites = gates,
                deadline = deadline,
                review = review.orEmpty().mapNotNull { (route, p) -> p?.let { route to it } }.toMap(),
                dryRun = bool(b["dry_run"]) ?: false,
                enabled = bool(b["enabled"]) ?: true,
                properties = b.entries.map { it.key to it.value },
                sourceLocation = d.source,
            )
        }

    private fun runAs(v: AutoValue?): WorkflowRunAs? =
        if (text(v) == "on_behalf_of") {
            WorkflowRunAs.OnBehalfOf
        } else {
            when (val r = AutomationBuilder.runAs(v)) {
                RunAsRef.Caller -> WorkflowRunAs.Caller
                RunAsRef.Author -> WorkflowRunAs.Author
                is RunAsRef.Identity -> WorkflowRunAs.Identity(r.name)
                null -> null
            }
        }
}
