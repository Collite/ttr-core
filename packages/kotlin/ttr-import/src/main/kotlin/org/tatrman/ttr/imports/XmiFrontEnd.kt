// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.imports

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.ttr.metadata.export.xmi.Uuid5
import org.tatrman.ttr.profile.ForeignTree
import org.tatrman.ttr.profile.ProfileException
import org.tatrman.ttr.profile.ProfileSpan
import org.tatrman.ttr.yaml.MAX_YAML_CODE_POINTS
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader

/**
 * MW-P5 S5.3 T2 (contracts §1) — the `xmi` front-end: an XMI 2.1 file (UML 2.x, the Enterprise Architect flavour with
 * `xmi:Extension`) becomes the tree
 *
 * ```
 * {model: {"@id", name, …, package}, elements: {<xmi:id>: <element>, …}, "@diagrams": [{"@id", name}, …]}
 * ```
 *
 * - **One tree per UML package** (MW-P5 S5.3a, ✅D-MW-91) that holds at least one element, in document order: its file
 *   is `<stem>/<package path>`, its `model.package` the package path (the `name`s of the packages below the model,
 *   `/`-joined, as `@xmi.package`; absent for elements right below the model), its `elements` that package's own.
 *   A profile's `package: {at: /model/package, verbatim: true}` makes each its own TTR package. References and
 *   `@outgoing` still resolve across the whole document; `@diagrams` ride on the first tree.
 * - **elements**: every `packagedElement` that is not a `uml:Package`, at any package depth, keyed by its `xmi:id`, in
 *   document order. Packages are not elements; an element names its enclosing packages in `@xmi.package`.
 * - **An element** (and, recursively, each child element: `ownedAttribute`, `ownedEnd`, `generalization`, `lowerValue`,
 *   …) is an object: `@xmi` — `{id, uuid, type, package?}`: the `xmi:id`, a UUIDv5 of it in [NAMESPACE] (the sidecar's
 *   `foreignId`), the `xmi:type` verbatim (`uml:Class`) and, on an element, the `name`s of its packages below the model,
 *   `/`-joined (a package called `db.retail` stays one segment); then its other XML attributes verbatim by their
 *   qualified names, and its child elements grouped by tag name into lists, in document order. Text content is `@text`.
 * - **References**: an `xmi:idref` (on a child such as `memberEnd`, or `<type xmi:idref=…/>`) and any other attribute whose
 *   whole value is the `xmi:id` of an element anywhere in the document (`type`, `general`, `client`, `supplier`,
 *   `association`) is a `$ref` node `{"$ref": <id>, "@name": <the target's name>}` (`@name` absent when the target has
 *   none or is not in the document), so a profile reads a referenced name without a join. The attribute form
 *   (`type="X"`) is one `$ref` object, the child form (`<type xmi:idref="X"/>`) a list of them under the tag; a
 *   profile reads both (✅R372-A). A name written both ways on one element is `ys/profile-invalid` at the element.
 * - **Stereotypes and tags**: a stereotype application (a child of `xmi:XMI` with a `base_<metaclass>` attribute, such as
 *   `<ttr-mdg:concept base_Class=…/>`) is folded into the element it applies to: its local name joins `@stereotypes` (a
 *   list, document order) and its other attributes join `@tags`. EA's extension adds what it carries for the same
 *   `xmi:idref` (`elements/element`, its `attributes/attribute`, `connectors/connector`): `properties` → `@properties`
 *   (a non-empty `stereotype` also joins `@stereotypes`; a `<documentation value=…>` is `@properties.documentation`),
 *   `tags/tag` → `@tags` (`name` → `value`; a stereotype application's value wins, wherever the extension sits — every
 *   application is read before any extension), and a connector's `source`/`target`
 *   → `@source`/`@target`: the end's `$ref` with `role` (the role's `name`) and `multiplicity` (EA's `type`, or the
 *   role's). EA cannot tell an empty value from none, so an empty tag or property value is absent (as a CSV cell is).
 * - **Outgoing connectors**: each `uml:Association` and `uml:Dependency` element is also listed on its source element's
 *   `@outgoing`, grouped by the connector's first stereotype (else its `xmi:type`), as `{"$ref", "@name", "@tags",
 *   "@target"}`; the source is EA's connector `source`, else, for a dependency, its `client` (and the target its
 *   `supplier`). An association EA's extension does not cover has no source and no ends (✅R372-B: UML's member ends
 *   carry no direction, and EA writes the destination end first), so it is on no `@outgoing` and has no
 *   `@source`/`@target`. An EA end without an `xmi:idref` is no end. A profile reads a participant list with
 *   `each at: /@outgoing/<stereotype>`.
 * - **Not read**: diagrams (EA's `diagrams/diagram` → `@diagrams` stubs `{"@id", name}`, which a profile ignores so the
 *   report lists them), everything else in `xmi:Extension` (layout, styles, project data, EA's primitive-type package —
 *   whose types still name `$ref`s), and `xmi:Documentation`.
 *
 * Determinism: the tree follows document order, so the same bytes give the same tree. Positions: each element's object
 * starts on the tree line of its XML start tag, so a diagnostic on an element names the line the author sees (a later
 * sibling group that starts above an earlier one's last line keeps that line). The XML is read with StAX, no DTD and no
 * external entities, in the encoding its declaration names (EA writes `windows-1252`); the input is refused above 4 ×
 * the reader budget in bytes before parsing, and the tree is held to the budget again. Malformed XML, a root that is
 * not `xmi:XMI`, an `xmi:id` declared twice or a non-package `packagedElement` without one (a cross-file `href` proxy
 * included: other files are not read) is `ys/profile-invalid` at its line and column.
 */
object XmiFrontEnd : FrontEnd {
    override val name = "xmi"

    override val records = "/elements"

    /**
     * The UUIDv5 namespace of `@uuid` (the sidecar's `foreignId`): UUIDv5 of `http://tatrman.org/ns/ttr-import/xmi-id`
     * in the RFC 4122 URL namespace, `@uuid` = UUIDv5(NAMESPACE, <xmi:id>) — a stable foreign id for any tool's ids,
     * EA's GUIDs included.
     */
    val NAMESPACE: UUID = Uuid5.of(Uuid5.URL, "http://tatrman.org/ns/ttr-import/xmi-id")

    /**
     * One tree per UML package that holds at least one element (MW-P5 S5.3a, ✅D-MW-91), in document order: the tree's
     * file is `<stem>/<package path>` (so a profile's file-scoped `package` operation applies per package), its label
     * the input's name (so a diagnostic names the XMI file and line). A document with no element is one tree, `<stem>`.
     * review-378 F2: the whole document is written and parsed **once**; each package's tree is a [ForeignTree.view] of it
     * (its own elements, `model.package` set), so the work grows with the document, not with packages × document.
     */
    internal data class MdgInput(
        val trees: List<ForeignTree>,
        val ignored: List<ImportReport.Ignored>,
        val warnings: List<String>,
        val physicalAssociations: List<MdgPhysicalAssociation>,
    )

    internal data class MdgPhysicalAssociation(
        val location: ProfileSpan,
        val xmiId: String,
        val name: String?,
        val tableIds: List<String>,
        val directed: Boolean,
    )

    override fun parse(files: List<Path>): List<ForeignTree> =
        parsePackages(files) { file, name -> tree(bytes(file), name) }

    /** Apply MDG type and association distinctions without changing the tree seen by other profiles. */
    internal fun parseMdg(
        files: List<Path>,
        flattenPackages: Boolean,
    ): MdgInput {
        val ignored = mutableListOf<ImportReport.Ignored>()
        val warnings = mutableListOf<String>()
        val physicalAssociations = mutableListOf<MdgPhysicalAssociation>()
        val trees =
            parsePackages(files) { file, name ->
                val builder =
                    Builder(read(bytes(file, name), name), name, mdg = true, flattenPackages = flattenPackages)
                builder.json().also {
                    ignored += builder.ignored
                    warnings += builder.warnings
                    physicalAssociations += builder.physicalAssociations
                }
            }
        return MdgInput(trees.map(ForeignTree::withConceptRoles), ignored, warnings, physicalAssociations)
    }

    private fun parsePackages(
        files: List<Path>,
        document: (Path, String) -> String,
    ): List<ForeignTree> =
        labelled(files).flatMap { (file, name) ->
            val stem = name.substringBeforeLast('.', name)
            val whole = ForeignTree.read(document(file, name), stem, name)
            split(whole.root.value.jsonObject).map { (pkg, value) ->
                if (pkg == null) whole else whole.view(value, "$stem/$pkg")
            }
        }

    /** The raw bytes, refused above 4 × the reader budget before anything is decoded. */
    internal fun bytes(
        file: Path,
        label: String = file.fileName.toString(),
    ): ByteArray {
        if (!Files.isRegularFile(file)) throw ReaderInputException("no input file $file")
        val limit = 4 * MAX_YAML_CODE_POINTS
        val bytes =
            try {
                Files.newInputStream(file).use { it.readNBytes(limit + 1) }
            } catch (e: IOException) {
                throw ReaderInputException("cannot read input $file (${e.javaClass.simpleName} ${e.message})")
            }
        if (bytes.size > limit) {
            throw ProfileException(
                "ys/profile-invalid",
                ProfileSpan(label, 1, 1, 1, 1, ""),
                "Input exceeds $limit bytes",
            )
        }
        return bytes
    }

    /** One parsed XML element: its qualified name, attributes in document order, children, text and position. */
    internal class XNode(
        val name: String,
        val attributes: List<Pair<String, String>>,
        val line: Int,
        val column: Int,
    ) {
        val children = mutableListOf<XNode>()
        val text = StringBuilder()

        fun attr(name: String): String? = attributes.firstOrNull { it.first == name }?.second

        val id: String? get() = attr("xmi:id")
    }

    /** The whole document as one tree, JSON text: every element, `model` without `package` (a view for specs). */
    internal fun tree(
        bytes: ByteArray,
        label: String,
    ): String = Builder(read(bytes, label), label).json()

    /**
     * One tree value per UML package path that holds an element, in document order (an element's `@xmi.package`, `""`
     * right below the model), each `model` with `package` (absent for `""`) and that package's elements only;
     * `@diagrams` ride on the first. No element → the whole tree, path null. Values only: [parse] makes them views.
     */
    internal fun split(whole: JsonObject): List<Pair<String?, JsonObject>> {
        val groups = LinkedHashMap<String, LinkedHashMap<String, JsonElement>>()
        whole.getValue("elements").jsonObject.forEach { (id, element) ->
            val pkg =
                ((element as? JsonObject)?.get("@xmi") as? JsonObject)
                    ?.get("package")
                    ?.jsonPrimitive
                    ?.content
                    .orEmpty()
            groups.getOrPut(pkg) { LinkedHashMap() }[id] = element
        }
        if (groups.isEmpty()) return listOf(null to whole)
        val model = whole.getValue("model").jsonObject
        return groups.entries.mapIndexed { i, (pkg, own) ->
            pkg to
                buildJsonObject {
                    put("model", if (pkg.isEmpty()) model else JsonObject(model + ("package" to JsonPrimitive(pkg))))
                    put("elements", JsonObject(own))
                    if (i == 0) whole["@diagrams"]?.let { put("@diagrams", it) }
                }
        }
    }

    /** [split] of the whole document's tree, as package paths (a view for specs). */
    internal fun trees(
        bytes: ByteArray,
        label: String,
    ): List<Pair<String?, JsonObject>> = split(Json.parseToJsonElement(tree(bytes, label)).jsonObject)

    private fun read(
        bytes: ByteArray,
        label: String,
    ): XNode {
        var reader: XMLStreamReader? = null
        try {
            reader = XmlInput.reader(bytes, label)
            val stack = ArrayList<XNode>()
            var root: XNode? = null
            while (reader.hasNext()) {
                when (reader.next()) {
                    XMLStreamConstants.START_ELEMENT -> {
                        val node =
                            XNode(
                                qualified(reader.prefix, reader.localName),
                                (0 until reader.attributeCount).map {
                                    qualified(reader.getAttributePrefix(it), reader.getAttributeLocalName(it)) to
                                        reader.getAttributeValue(it)
                                },
                                reader.location.lineNumber,
                                reader.location.columnNumber,
                            )
                        if (stack.isEmpty()) {
                            if (root != null) fail(label, node.line, node.column, "XMI has a second root element")
                            if (reader.localName != "XMI" || reader.namespaceURI?.contains("/XMI/") != true) {
                                fail(label, node.line, node.column, "The root element is ${node.name}, not xmi:XMI")
                            }
                            root = node
                        } else {
                            stack.last().children += node
                        }
                        stack += node
                    }
                    XMLStreamConstants.END_ELEMENT -> stack.removeAt(stack.lastIndex)
                    XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA ->
                        stack.lastOrNull()?.text?.append(reader.text)
                    else -> Unit
                }
            }
            return root ?: fail(label, 1, 1, "XMI has no root element")
        } catch (e: XMLStreamException) {
            val location = e.location
            fail(
                label,
                location?.lineNumber ?: 1,
                location?.columnNumber ?: 1,
                e.message?.substringAfter("Message: ")?.trim() ?: "XML syntax error",
            )
        } finally {
            reader?.close()
        }
    }

    private fun qualified(
        prefix: String?,
        local: String,
    ) = if (prefix.isNullOrEmpty()) local else "$prefix:$local"

    internal fun fail(
        label: String,
        line: Int,
        column: Int,
        message: String,
    ): Nothing {
        XmlInput.fail(label, line, column, message)
    }

    /** Folds the parsed document into the tree and writes it as JSON text, element objects on their XML lines. */
    private class Builder(
        private val root: XNode,
        private val label: String,
        private val mdg: Boolean = false,
        private val flattenPackages: Boolean = false,
    ) {
        val ignored = mutableListOf<ImportReport.Ignored>()
        val warnings = mutableListOf<String>()
        val physicalAssociations = mutableListOf<MdgPhysicalAssociation>()
        private val byId = LinkedHashMap<String, XNode>()
        private val stereotypes = HashMap<String, MutableList<String>>()
        private val tags = HashMap<String, LinkedHashMap<String, String>>()
        private val applied = HashMap<String, MutableSet<String>>()
        private val properties = HashMap<String, LinkedHashMap<String, String>>()
        private val ends = HashMap<String, LinkedHashMap<String, End>>()
        private val outgoing = LinkedHashMap<String, LinkedHashMap<String, MutableList<Element>>>()
        private val diagrams = mutableListOf<XNode>()
        private val model: XNode?
        private val elements = mutableListOf<Element>()
        private val packagesById: Map<String, String>
        private val omittedAssociations: Set<String>

        /** A collected `packagedElement`: its `xmi:id`, node and package path. */
        private class Element(
            val id: String,
            val node: XNode,
            val pkg: String,
        )

        /** An EA connector end that names its element. */
        private class End(
            val ref: String,
            val node: XNode,
        )

        init {
            index(root)
            model = root.children.firstOrNull { it.name == "uml:Model" }
            model?.let { collect(it, emptyList()) }
            packagesById = if (mdg) elements.associate { it.id to it.pkg } else emptyMap()
            // Every stereotype application before any extension, so an application's value wins wherever EA put its
            // extension (review-372 F7).
            val others = root.children.filter { it.name != "uml:Model" && it.name != "xmi:Documentation" }
            others.filter { it.name != "xmi:Extension" }.forEach(::application)
            others.filter { it.name == "xmi:Extension" }.forEach(::extension)
            omittedAssociations = elements.filter(::omitAssociation).mapTo(HashSet()) { it.id }
            connectors()
        }

        private fun index(node: XNode) {
            node.id?.let { id ->
                if (byId.put(id, node) != null) fail(label, node.line, node.column, "xmi:id $id is declared twice")
            }
            node.children.forEach(::index)
        }

        /**
         * Every non-package `packagedElement` below [node], with its package path. review-378 F5: a `uml:Package` above an
         * element whose `name` is empty or contains `/` would give a path another package can have (`a/b` vs `a` → `b`),
         * so it is `ys/profile-invalid` at that package; a package with no element below it is not checked.
         */
        private fun collect(
            node: XNode,
            packages: List<XNode>,
        ) {
            for (child in node.children.filter { it.name == "packagedElement" }) {
                if (child.attr("xmi:type") == "uml:Package") {
                    collect(child, packages + child)
                } else {
                    val id =
                        child.id ?: fail(
                            label,
                            child.line,
                            child.column,
                            if (child.attr("href") != null) {
                                "packagedElement ${child.attr(
                                    "href",
                                )} has no xmi:id: cross-file references (href) are not read"
                            } else {
                                "packagedElement has no xmi:id"
                            },
                        )
                    packages
                        .firstOrNull {
                            val name = it.attr("name")
                            name.isNullOrEmpty() || '/' in name
                        }?.let {
                            fail(
                                label,
                                it.line,
                                it.column,
                                "uml:Package ${it.id ?: "(no xmi:id)"} has no usable name (empty or containing '/')",
                            )
                        }
                    elements += Element(id, child, packages.joinToString("/") { it.attr("name")!! })
                }
            }
        }

        /** A stereotype application: `<prefix:Stereotype base_<Metaclass>="<id>" tag="value" …/>`. */
        private fun application(node: XNode) {
            val base = node.attributes.firstOrNull { it.first.startsWith("base_") }?.second ?: return
            if (base !in byId) return
            val name = node.name.substringAfter(':')
            stereotypes.getOrPut(base) { mutableListOf() }.let { if (name !in it) it += name }
            val target = tags.getOrPut(base) { LinkedHashMap() }
            val mine = applied.getOrPut(base) { mutableSetOf() }
            for ((key, value) in node.attributes) {
                if (key == "xmi:id" || key.startsWith("base_")) continue
                if (value.isNotEmpty()) target[key] = value
                mine += key
            }
        }

        /** EA's `xmi:Extension`: properties, tags and connector ends by `xmi:idref`; diagrams as stubs. */
        private fun extension(node: XNode) {
            for (group in node.children) {
                when (group.name) {
                    "elements", "connectors" ->
                        for (item in group.children) {
                            eaItem(item)
                            item.children.filter { it.name == "attributes" }.forEach { attributes ->
                                attributes.children.forEach(::eaItem)
                            }
                        }
                    "diagrams" -> diagrams += group.children.filter { it.name == "diagram" }
                    else -> Unit
                }
            }
        }

        private fun eaItem(item: XNode) {
            val id = item.attr("xmi:idref") ?: return
            if (id !in byId) return
            for (child in item.children) {
                when (child.name) {
                    "properties" -> {
                        val map = properties.getOrPut(id) { LinkedHashMap() }
                        child.attributes.forEach { (key, value) -> if (value.isNotEmpty()) map[key] = value }
                        child.attr("stereotype")?.takeIf { it.isNotEmpty() }?.let { st ->
                            stereotypes.getOrPut(id) { mutableListOf() }.let { if (st !in it) it += st }
                        }
                    }
                    "tags" -> {
                        val target = tags.getOrPut(id) { LinkedHashMap() }
                        val mine = applied[id].orEmpty()
                        for (tag in child.children.filter { it.name == "tag" }) {
                            val key = tag.attr("name") ?: continue
                            val value = tag.attr("value").orEmpty()
                            if (key !in mine && value.isNotEmpty()) target[key] = value
                        }
                    }
                    // EA writes an attribute's or a connector's notes as <documentation value=…/>.
                    "documentation" ->
                        child.attr("value")?.takeIf { it.isNotEmpty() }?.let {
                            properties.getOrPut(id) { LinkedHashMap() }.putIfAbsent("documentation", it)
                        }
                    // An end without an idref names no element: no end (review-372 F4).
                    "source", "target" ->
                        child.attr("xmi:idref")?.takeIf { it.isNotEmpty() }?.let {
                            ends.getOrPut(id) { LinkedHashMap() }[child.name] = End(it, child)
                        }
                    else -> Unit
                }
            }
        }

        /**
         * The source of each association/dependency element, for `@outgoing`: EA's connector source, else a dependency's
         * `client`. An association EA does not cover has none (✅R372-B).
         */
        private fun connectors() {
            for (element in elements) {
                if (element.id in omittedAssociations) continue
                val type = element.node.attr("xmi:type")
                if (type != "uml:Association" && type != "uml:Dependency") continue
                val source = end(element, "source", "client") ?: continue
                if (source !in byId) continue
                val group = stereotypes[element.id]?.firstOrNull() ?: type
                outgoing.getOrPut(source) { LinkedHashMap() }.getOrPut(group) { mutableListOf() } += element
            }
        }

        /** EA's connector [end] of [connector], else a dependency's [dependency] attribute (`client`/`supplier`). */
        private fun end(
            connector: Element,
            end: String,
            dependency: String,
        ): String? =
            ends[connector.id]?.get(end)?.ref
                ?: connector.node.attr(dependency).takeIf { connector.node.attr("xmi:type") == "uml:Dependency" }

        private fun omitAssociation(element: Element): Boolean {
            val node = element.node
            if (!mdg || node.attr("xmi:type") != "uml:Association") return false
            val ea = ends[element.id]
            // Direction is immaterial here. When EA supplies ends, keep its evidence even if an ID does not resolve.
            val endIds =
                if (ea != null) {
                    listOf(ea["source"]?.ref, ea["target"]?.ref)
                } else {
                    node.children
                        .filter { it.name == "ownedEnd" }
                        .map { end ->
                            val attribute = end.attr("type")
                            val child = end.children.firstOrNull { it.name == "type" }
                            if (attribute != null && child != null) {
                                fail(label, end.line, end.column, "type is written both as an attribute and as a child")
                            }
                            attribute ?: child?.attr("xmi:idref")
                        }
                }
            if (endIds.size != 2) return false
            val tableEnds =
                endIds.count {
                    "table" in stereotypes[it].orEmpty() &&
                        byId[it]?.attr("xmi:type") == "uml:Class"
                }
            if (tableEnds != 2 && "relation" !in stereotypes[element.id].orEmpty()) return false
            val path = "/elements/" + element.id.replace("~", "~0").replace("/", "~1")
            val unresolved = endIds.count { it != null && it !in byId }
            if (unresolved > 0 || tableEnds == 1) {
                val detail = if (unresolved > 0) "unresolved endpoint reference" else "mixed table and other endpoints"
                warnings += "xm/association-ends: ${node.attr("name") ?: element.id}: $detail — " +
                    "$label ${node.line}:${node.column} $path (${endIds.joinToString { it ?: "<missing>" }})"
            }
            val reason =
                when {
                    tableEnds == 2 -> "physical XMI association has table endpoints outside logical ER import"
                    ea != null && unresolved == 2 -> "XMI association has two unresolved EA endpoints"
                    else -> return false
                }
            if (tableEnds == 2) {
                physicalAssociations +=
                    MdgPhysicalAssociation(
                        XmlInput.span(label, node.line, node.column).copy(path = path),
                        element.id,
                        node.attr("name"),
                        endIds.filterNotNull(),
                        directed = ea != null,
                    )
            }
            ignored += ImportReport.Ignored(label, node.line, node.column, path, reason, node.attr("name"))
            return true
        }

        // ---- JSON text, positioned ----

        private val out = StringBuilder()
        private var line = 1

        private fun at(target: Int) {
            while (line < target) {
                out.append('\n')
                line++
            }
        }

        private fun string(value: String) = out.append(JsonPrimitive(value).toString())

        private fun key(name: String) {
            string(name)
            out.append(": ")
        }

        /** The whole tree as JSON text: every element, no `model.package`, `@diagrams` ([split] makes the packages). */
        fun json(): String {
            out.setLength(0)
            line = 1
            out.append("{")
            key("model")
            out.append("{")
            var first = true

            fun sep() {
                if (!first) out.append(", ")
                first = false
            }
            model?.let { m ->
                at(m.line)
                m.id?.let {
                    sep()
                    key("@id")
                    string(it)
                }
                for ((k, v) in m.attributes) {
                    if (k == "xmi:id" || k == "xmi:type") continue
                    sep()
                    key(k)
                    string(v)
                }
            }
            out.append("}, ")
            key("elements")
            out.append("{")
            elements.filterNot { it.id in omittedAssociations }.forEachIndexed { i, e ->
                if (i > 0) out.append(", ")
                at(e.node.line)
                key(e.id)
                element(e.node, e.pkg)
            }
            out.append("}")
            if (diagrams.isNotEmpty()) {
                out.append(", ")
                at(diagrams.first().line)
                key("@diagrams")
                out.append("[")
                diagrams.forEachIndexed { i, d ->
                    if (i > 0) out.append(", ")
                    at(d.line)
                    out.append("{")
                    key("@id")
                    string(d.attr("xmi:id") ?: "")
                    d.children
                        .firstOrNull { it.name == "properties" }
                        ?.attr("name")
                        ?.let {
                            out.append(", ")
                            key("name")
                            string(it)
                        }
                    out.append("}")
                }
                out.append("]")
            }
            out.append("}\n")
            return out.toString()
        }

        private fun dbSchema(node: XNode): String? {
            if (!mdg || node.attr("xmi:type") != "uml:Class") return null
            val kinds = stereotypes[node.id].orEmpty()
            if ("table" !in kinds && "view" !in kinds) return null
            val classifierTags = tags[node.id] ?: return null
            classifierTags["schema"]?.let { return it }
            if ("view" !in kinds) return null
            // The MDG view stereotype carries the writer's db.<schema>.<original name> tag.
            val name = node.attr("name")?.takeIf { it.isNotEmpty() } ?: return null
            val qualified = classifierTags["qname"] ?: return null
            if (!qualified.startsWith("db.")) return null
            val schemaAndName = qualified.removePrefix("db.")
            if (name == qualified) {
                // An already qualified label uses the DB reference layout: model, schema, then the full local name.
                return schemaAndName.substringBefore('.', missingDelimiterValue = "").takeIf { it.isNotEmpty() }
            }
            val suffix = ".$name"
            return schemaAndName.takeIf { it.endsWith(suffix) }?.removeSuffix(suffix)?.takeIf { it.isNotEmpty() }
        }

        private fun element(
            node: XNode,
            pkg: String?,
            mdgAttributePackage: String? = null,
            mdgTypePackage: String? = null,
        ) {
            out.append("{")
            var first = true

            fun sep() {
                if (!first) out.append(", ")
                first = false
            }
            val id = node.id
            val dbSchema = pkg?.let { dbSchema(node) }
            val xmi =
                buildList {
                    id?.let {
                        add("id" to it)
                        add("uuid" to Uuid5.of(NAMESPACE, it).toString())
                    }
                    node.attr("xmi:type")?.let { add("type" to it) }
                    pkg?.let { add("package" to it) }
                }
            if (xmi.isNotEmpty()) {
                sep()
                key("@xmi")
                map(xmi.toMap())
            }
            if (id != null) {
                stereotypes[id]?.let { list ->
                    sep()
                    key("@stereotypes")
                    out.append(list.joinToString(", ", "[", "]") { JsonPrimitive(it).toString() })
                }
                val authoredTags = tags[id].orEmpty()
                val elementTags =
                    if (dbSchema != null && "schema" !in authoredTags) {
                        authoredTags + ("schema" to dbSchema)
                    } else {
                        authoredTags
                    }
                if (elementTags.isNotEmpty()) {
                    sep()
                    key("@tags")
                    map(elementTags)
                }
                if (mdg && node.attr("xmi:type") == "uml:Class" && "hierarchy" in stereotypes[id].orEmpty()) {
                    authoredTags["levels"]?.let { levels ->
                        // The legacy MDG tag carries only the ordered attribute names.
                        sep()
                        key("@levelNames")
                        out.append(
                            levels.split(';').joinToString(", ", "[", "]") { JsonPrimitive(it.trim()).toString() },
                        )
                    }
                }
                properties[id]?.takeIf { it.isNotEmpty() }?.let {
                    sep()
                    key("@properties")
                    map(it)
                }
                if (mdg && node.name == "ownedAttribute" && "column" in stereotypes[id].orEmpty()) {
                    val typeId = node.attr("type") ?: node.children.firstOrNull { it.name == "type" }?.attr("xmi:idref")
                    val primitive = byId[typeId]?.takeIf { it.attr("xmi:type") == "uml:PrimitiveType" }?.attr("name")
                    if (!primitive.isNullOrEmpty()) {
                        sep()
                        key("@primitive")
                        string(primitive)
                    }
                }
                ends[id]?.let { e ->
                    for (end in listOf("source", "target")) {
                        val found = e[end] ?: continue
                        sep()
                        key("@$end")
                        end(found)
                    }
                }
                outgoing[id]?.let { groups ->
                    sep()
                    key("@outgoing")
                    out.append("{")
                    groups.entries.forEachIndexed { i, (group, list) ->
                        if (i > 0) out.append(", ")
                        key(group)
                        out.append("[")
                        list.forEachIndexed { j, c ->
                            if (j > 0) out.append(", ")
                            connector(c)
                        }
                        out.append("]")
                    }
                    out.append("}")
                }
            }
            for ((k, v) in node.attributes) {
                if (k == "xmi:id" || k == "xmi:type") continue
                sep()
                if (k == "xmi:idref") {
                    referenceFields(v, node, mdgTypePackage)
                    continue
                }
                key(k)
                if (mdgAttributePackage != null && k == "type") {
                    out.append("{")
                    referenceFields(v, node, mdgAttributePackage)
                    out.append("}")
                } else if (k != "name" && v in byId) {
                    ref(v, node)
                } else if (k == "name" && dbSchema != null) {
                    string(v.removePrefix("db.$dbSchema."))
                } else {
                    string(v)
                }
            }
            node.text
                .toString()
                .trim()
                .takeIf { it.isNotEmpty() }
                ?.let {
                    sep()
                    key("@text")
                    string(it)
                }
            val groups = LinkedHashMap<String, MutableList<XNode>>()
            node.children.forEach { groups.getOrPut(it.name) { mutableListOf() } += it }
            for ((name, children) in groups) {
                // One key per name: the attribute and the child form of one reference cannot both be kept (review-372 F2).
                if (node.attr(name) != null) {
                    fail(label, node.line, node.column, "$name is written both as an attribute and as a child")
                }
                sep()
                key(name)
                out.append("[")
                children.forEachIndexed { i, child ->
                    if (i > 0) out.append(", ")
                    at(child.line)
                    element(
                        child,
                        null,
                        mdgAttributePackage =
                            pkg.takeIf { mdg && name == "ownedAttribute" && "dimension" in stereotypes[id].orEmpty() },
                        mdgTypePackage = mdgAttributePackage.takeIf { name == "type" },
                    )
                }
                out.append("]")
            }
            out.append("}")
        }

        private fun ref(
            id: String,
            node: XNode,
            nameOverride: String? = null,
        ) {
            out.append("{")
            referenceFields(id, node, nameOverride = nameOverride)
            out.append("}")
        }

        private fun referenceFields(
            id: String,
            node: XNode,
            mdgTypePackage: String? = null,
            nameOverride: String? = null,
        ) {
            val target = byId[id]
            val name = target?.attr("name")
            if (mdgTypePackage != null && name.isNullOrEmpty()) {
                fail(
                    label,
                    node.line,
                    node.column,
                    "MD attribute type '$id' does not resolve to a named UML element",
                )
            }
            key("\$ref")
            string(id)
            if (name != null) {
                out.append(", ")
                val domain =
                    mdgTypePackage != null &&
                        target.attr("xmi:type") == "uml:DataType" &&
                        "domain" in stereotypes[id].orEmpty()
                key(if (domain) "@domain" else "@name")
                val targetPackage = packagesById[id]
                string(
                    if (domain &&
                        !flattenPackages &&
                        !targetPackage.isNullOrEmpty() &&
                        targetPackage != mdgTypePackage
                    ) {
                        "${targetPackage.replace('/', '.')}.md.domain.$name"
                    } else {
                        nameOverride ?: name
                    },
                )
            }
        }

        private fun end(found: End) {
            val node = found.node
            out.append("{")
            key("\$ref")
            string(found.ref)
            byId[found.ref]?.attr("name")?.let {
                out.append(", ")
                key("@name")
                string(it)
            }
            val role = node.children.firstOrNull { it.name == "role" }
            role?.attr("name")?.takeIf { it.isNotEmpty() }?.let {
                out.append(", ")
                key("role")
                string(it)
            }
            // EA writes the multiplicity on the end's <type>; the XM-P1 writer on its <role>.
            val multiplicity =
                node.children
                    .filter { it.name == "type" || it.name == "role" }
                    .firstNotNullOfOrNull { it.attr("multiplicity")?.takeIf { m -> m.isNotEmpty() } }
            multiplicity?.let {
                out.append(", ")
                key("multiplicity")
                string(it)
            }
            out.append("}")
        }

        private fun connector(element: Element) {
            val id = element.id
            val node = element.node
            out.append("{")
            key("\$ref")
            string(id)
            node.attr("name")?.let {
                out.append(", ")
                key("@name")
                string(it)
            }
            tags[id]?.takeIf { it.isNotEmpty() }?.let {
                out.append(", ")
                key("@tags")
                map(it)
            }
            end(element, "target", "supplier")?.let { t ->
                out.append(", ")
                key("@target")
                ref(t, node, roleParticipantName(element, t))
            }
            out.append("}")
        }

        private fun roleParticipantName(
            association: Element,
            targetId: String,
        ): String? {
            if (!mdg || flattenPackages || "involves" !in stereotypes[association.id].orEmpty()) return null
            if (tags[targetId]?.get("cnKind") != "role") return null
            val targetPackage = packagesById[targetId]?.takeIf { it.isNotEmpty() } ?: return null
            val sourcePackage = end(association, "source", "client")?.let(packagesById::get)
            if (targetPackage == sourcePackage) return null
            val name = byId[targetId]?.attr("name") ?: return null
            return "cn.${targetPackage.replace('/', '.')}.$name"
        }

        private fun map(values: Map<String, String>) {
            out.append(
                values.entries.joinToString(", ", "{", "}") { (k, v) ->
                    "${JsonPrimitive(k)}: ${JsonPrimitive(v)}"
                },
            )
        }
    }
}
