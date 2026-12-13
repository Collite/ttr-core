# Import a model into Enterprise Architect

The metadata library projects a TTR model to XMI 2.1 with the Tatrman MDG Technology, so Sparx Enterprise Architect
(EA) can show it with TTR stereotypes.

## Steps

1. Generate the MDG Technology:

    ```sh
    ./gradlew :packages:kotlin:ttr-metadata:renderTtrMdg
    ```

    The file is `packages/kotlin/ttr-metadata/build/distributions/ttr-mdg.xml`. Each `grammar/v*` publish run also
    attaches it as the workflow artifact `ttr-mdg-<version>`.

2. Export the model as XMI with the `ttr-metadata` CLI ([Metadata loader CLI](../manual/metadata-cli.md)):

    ```sh
    ttr-metadata export <checkout> --format xmi --profile ttr-mdg/1 --out <dir>
    ```

3. In EA, use **Specialize → Technologies → Import MDG Technology** and choose the XML.
   Enable **Tatrman TTR** in Manage Technologies; verify entity, concept, metric and the other stereotypes.
4. Use **Publish → Import XMI** to import the projection into an empty package. A ready-made fixture is
   `packages/kotlin/ttr-metadata/src/test/resources/xm-goldens/xmi/xm-world.xmi`.

## How to check it worked

For the fixture, EA shows the cn, er, md and db.retail packages, the class stereotypes, qname and other tagged
values, typed attributes, two sale_buyer associations with 0..* / 1 multiplicities, labelled involves associations,
generalization and grounds dependencies. No diagrams are generated.

An import into a live EA installation is not verified by the test suite (unverified); the suite compares the XMI
bytes against goldens only.

## What the projection carries

The library facade accepts `ExportRequest(format = "xmi", profile = "ttr-mdg/1")`;
that profile is the default. It returns one UTF-8 XMI 2.1 document, also for multiple
models. Explicit lexicon export returns `L-XMI-2`; synonyms on model elements flatten
to `lang:form;…`. The profile `ea-erd/1` is reserved and not built.
Descriptions use English; expression bodies, full lexicon data and layouts are outside
this projection. Out-of-scope targets are minimal placeholders in External; they retain
stable ids without importing their bodies.

Ids use RFC 4122 UUIDv5 with the URL namespace and the object's IRI, formatted as
`EAID_<UPPERCASE_UUID_WITH_UNDERSCORES>`. Authored concept IRIs win. Packages, primitive
types, associations ends, stereotype applications and unnamed semantic edges have
stable synthetic IRIs; changing a label on a named node preserves its identity.
The `Types` package holds each distinct primitive type once. Standalone properties
are owned by an auxiliary `Attributes` class. Relation-type concepts retain
`cnKind=relation_type`; a foreign key uses the relation stereotype and 0..* / 1 defaults.

Reference MDG shape: [Sparx Testing technology](https://sparxsystems.org/downloads/mdg_technology/testing-technology.xml),
linked by [Sparx MDG downloads](https://sparxsystems.com/resources/mdg_tech/).
The checked-in original and its attribution are test-only; no Sparx content ships in the metadata jar.
