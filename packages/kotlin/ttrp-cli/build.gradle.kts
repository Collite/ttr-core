// SPDX-License-Identifier: Apache-2.0
plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    `java-library`
    `maven-publish`
    alias(libs.plugins.maven.publish.vanniktech)
    application
}

// AU-export S1.5.9 review-340: `ttr.runtimeClasspath` for Slf4jProviderSpec.
apply(from = rootProject.file("gradle/runtime-classpath-components.gradle.kts"))

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
    // What the live specs run on: a change of it is a reason to run again, and no `--rerun` is needed.
    for (name in listOf("TTRP_CONFORM_PG", "TTR_CONN_ERP_PG", "TTRP_CONFORM_POLARS")) {
        inputs.property(name, providers.environmentVariable(name).orElse(""))
    }
    // Arrow Java (via ttrp-conform's ArrowIo, used by HeroConformLiveTest) needs nio access.
    jvmArgs("--add-opens=java.base/java.nio=ALL-UNNAMED")
    systemProperty("updateGolden", System.getProperty("updateGolden") ?: "false")
    // ToolchainVersionTest: the version the build stamped must be this project version.
    systemProperty("ttrp.expectedVersion", project.version.toString())
    // ActionDisplayBundleTest / ActionDisplayCliTest / ActionDisplayRunTest / ToolchainVersionTest read the shared
    // action-display fixture project in ttrp-frontend's test resources (found by walking up the tree): declare it,
    // so editing a fixture re-runs this task instead of leaving it UP-TO-DATE.
    inputs
        .dir(rootProject.file("packages/kotlin/ttrp-frontend/src/test/resources/display"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("displayFixture")
    // TtrpTestCliSpec runs the golden cases of ttrp-graph's fixtures.
    inputs
        .dir(rootProject.file("packages/kotlin/ttrp-graph/src/test/resources/fixtures"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("ruleSetFixtures")
    // Read by the tests where they stand, so a change of one is a reason to run again.
    inputs
        .dir(
            rootProject.file("packages/kotlin/ttrp-conform/src/test/eval"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(
            rootProject.file("packages/kotlin/ttrp-conform/src/test/resources/recipes/hartland"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .file(
            rootProject.file("packages/kotlin/ttrp-conform/src/test/resources/seed/md_seed.sql"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(
            rootProject.file("packages/kotlin/ttrp-doc/src/test/resources/docs"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(
            rootProject.file("packages/kotlin/ttrp-frontend/src/test/resources/recipes"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(
            rootProject.file("packages/kotlin/ttrp-frontend/src/test/resources/resolution"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(
            rootProject.file("packages/kotlin/ttrp-frontend/src/test/resources/ttrb-rules"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
}

// The toolchain version every bundle records (`manifest.json` / `<prog>.compile-record.json` `toolchain`) and
// `ttrp --version` prints: the Gradle project version (`-Pversion=0.14.0` on a release build), stamped at build time
// into a generated resource read by `ToolchainVersion` — and into the jar manifest's `Implementation-Version`.
val toolchainVersion = project.version.toString()
val generateToolchainVersion by tasks.registering {
    val out = layout.buildDirectory.dir("generated/toolchain-version")
    inputs.property("version", toolchainVersion)
    outputs.dir(out)
    doLast {
        val f = out.get().file("org/tatrman/ttrp/cli/toolchain-version.properties").asFile
        f.parentFile.mkdirs()
        f.writeText("version=$toolchainVersion\n")
    }
}
sourceSets.main {
    resources.srcDir(generateToolchainVersion)
}
tasks.jar {
    manifest {
        attributes("Implementation-Title" to "ttrp-cli", "Implementation-Version" to toolchainVersion)
    }
}

// The thin `ttrp check` front-half dispatch (S2 — the full build/run/explain/conform
// CLI, and its framework choice, land in P3). Hand-rolled arg dispatch, no framework.
application {
    mainClass = "org.tatrman.ttrp.cli.MainKt"
    // Same nio-access requirement as the test task above (Arrow Java, via ttrp-conform's
    // ArrowIo) — without it the installed/distributed `ttrp-cli` binary crashes on `conform`.
    applicationDefaultJvmArgs = listOf("--add-opens=java.base/java.nio=ALL-UNNAMED")
}

dependencies {
    // An application binds its own SLF4J provider; libraries never do (AU-export S1.5.9 / review-340 H1).
    runtimeOnly(libs.slf4j.nop)
    // The process of a workflow, in the bundle that `ttrp build` writes.
    runtimeOnly(project(":packages:kotlin:ttr-emit-camunda"))
    implementation(project(":packages:kotlin:ttrp-frontend"))
    implementation(project(":packages:kotlin:ttrp-graph"))
    implementation(project(":packages:kotlin:ttrp-emit"))
    implementation(project(":packages:kotlin:ttrp-doc"))
    // PL-P5.S1 — the emit SPI + the built-in bash plugin (the launcher is emitted through the SPI, not inline).
    implementation(project(":packages:kotlin:ttrp-emit-spi"))
    runtimeOnly(project(":packages:kotlin:ttr-emit-bash"))
    // PL-P5.S3 — the Kestra emit plugin, in-tree (a built-in target: `emit-determinism --plugin org.tatrman:ttr-emit-kestra`).
    runtimeOnly(project(":packages:kotlin:ttr-emit-kestra"))
    // PL-P5.S4 — the Airflow 3 emit plugin, in-tree (built-in target org.tatrman:ttr-emit-airflow3).
    runtimeOnly(project(":packages:kotlin:ttr-emit-airflow3"))
    implementation(project(":packages:kotlin:ttrp-conform"))
    // AU-core-P2 · S2.4 — `ttrp conform --engines pg,duckdb` runs a recipe's statements over JDBC (RecipeConformCli).
    runtimeOnly(libs.postgresql)
    runtimeOnly(libs.duckdb.jdbc)
    implementation(project(":packages:kotlin:ttr-metadata"))
    // PL-P1.S2: `ttr fetch` writes archives into the snapshot cache.
    implementation(project(":packages:kotlin:ttr-snapshot"))
    // PL-P2.S7: `ttr deploy` packs the built bundle into its verbatim F-lite tar (§6). Pinned
    // commons-compress (same as the snapshot writer) keeps the packed tar — and thus its bundleHash —
    // byte-deterministic across builds of the same bundle.
    implementation(libs.apache.commons.compress.snapshot)
    implementation(libs.kotlinx.ser.json)
    implementation(libs.clikt)
    // S6-B: the connected-mode member catalog (`--connected`) talks to ttr-designer-server's ttrm/*
    // over WS. The Ktor client lives here (NOT ttr-metadata — its runtime classpath bans io.ktor).
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.websockets)
    implementation(libs.kotlinx.coroutines.core)
    // PL-P5.S2 — verify a plugin jar's detached OpenPGP signature (`<jar>.asc`) before isolated load (H-6).
    implementation(libs.bundles.bouncycastle)
    testImplementation(libs.bundles.kotest)
    // review-071 T-P1: MdConformLiveTest self-seeds md_seed.sql via JDBC so the live read conform is
    // independent of any prior write suite's mutations (the same driver ttrp-conform uses).
    testImplementation(libs.postgresql)
    // PL-P1.S3: validate the GENERATED v2 manifest against the PL-P0 JSON Schema.
    testImplementation(libs.json.schema.validator)
    // Shared world/model fixture project (contracts §8) for the CLI component test.
    testImplementation(testFixtures(project(":packages:kotlin:ttr-metadata")))
    // The translator over a model in memory, for what a fingerprint must hold of the model (ModelReadsGuardSpec).
    testImplementation(testFixtures(project(":packages:kotlin:ttr-translator")))
    // S6-B connected-compile E2E: boot a real ttr-designer-server on a port + an in-memory H2 member DB.
    testImplementation(project(":packages:kotlin:ttr-designer-server"))
    testImplementation(libs.ktor.server.cio)
    testImplementation(libs.h2)
}

ktlint {
    filter {
        exclude("**/generated/**")
        exclude { it.file.path.contains("/generated-src/antlr/") }
    }
}

// AG-14 (2026-10-02): published in the `grammar` bundle (one api closure with ttr-metadata — PUBLISHING.md),
// to GitHub Packages on every grammar tag and to Maven Central on `-RELEASE` ones.
mavenPublishing {
    publishToMavenCentral()
    if (providers.environmentVariable("ORG_GRADLE_PROJECT_signingInMemoryKey").isPresent ||
        providers.gradleProperty("signingInMemoryKey").isPresent
    ) {
        signAllPublications()
    }
    coordinates("org.tatrman", "ttrp-cli", version.toString())
    pom {
        name.set("TTR-P CLI")
        description.set("the ttrp binary (S2): build/run/explain/conform")
        inceptionYear.set("2026")
        url.set("https://github.com/Collite/ttr-core")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("collite")
                name.set("Collite")
                url.set("https://github.com/Collite")
            }
        }
        scm {
            connection.set("scm:git:https://github.com/Collite/ttr-core.git")
            developerConnection.set("scm:git:git@github.com:Collite/ttr-core.git")
            url.set("https://github.com/Collite/ttr-core")
        }
    }
}

publishing {
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/Collite/ttr-core")
            credentials {
                username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GITHUB_ACTOR")
                password = providers.gradleProperty("gpr.token").orNull ?: System.getenv("GITHUB_TOKEN")
            }
        }
    }
}

// AG-14: the self-contained CLI distribution (`bin/ttrp-cli` + `lib/*.jar`) rides on the same publication as
// `org.tatrman:ttrp-cli:<v>:dist@zip`, so a host with no JVM build (ai-models CI) downloads and runs `ttrp`
// from the registry it already reads.
publishing.publications.withType<MavenPublication>().configureEach {
    artifact(tasks.named("distZip")) { classifier = "dist" }
}
