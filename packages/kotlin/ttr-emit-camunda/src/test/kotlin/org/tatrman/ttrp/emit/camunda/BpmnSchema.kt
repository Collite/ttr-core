// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.camunda

import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.transform.stream.StreamSource
import javax.xml.validation.SchemaFactory

/** [xml] against the BPMN schema and the schema of the engine's own attributes that a workflow's process may have. */
internal fun validateBpmn(xml: String) {
    val factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI)
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "")
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "file")
    val sources =
        listOf("BPMN20.xsd", "camunda-workflow.xsd").map {
            StreamSource(requireNotNull(WorkflowTexts::class.java.getResource("/schema/$it")).toExternalForm())
        }
    val schema = factory.newSchema(sources.toTypedArray())
    schema.newValidator().validate(StreamSource(StringReader(xml)))
}
