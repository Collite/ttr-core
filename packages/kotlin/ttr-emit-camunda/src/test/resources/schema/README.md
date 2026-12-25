# Offline BPMN validation resources

`BPMN20.xsd`, `Semantic.xsd`, `BPMNDI.xsd`, `DI.xsd` and `DC.xsd` are copied, with indentation and trailing whitespace
normalized, from
[Camunda 8.8.0's BPMN model resources](https://github.com/camunda/camunda/tree/8.8.0/zeebe/bpmn-model/src/main/resources).
They are the standard OMG BPMN 2.0/DI schema set.

The upstream directory publishes no schema of the engine's extensions. `camunda-workflow.xsd` is written here: a strict
schema of the extensions that a workflow's process has. It is no official schema, and it replaces no run on an engine.
The specs load it beside the standard one, whose lax reading of extensions would pass anything.
