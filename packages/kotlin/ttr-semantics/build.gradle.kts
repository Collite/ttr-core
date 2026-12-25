// SPDX-License-Identifier: Apache-2.0
plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
    `java-library`
    `java-test-fixtures` // MD dot-path S1 — shared `.ttrm` fixture home for S2–S7 (mirrors ttr-metadata)
    `maven-publish`
    alias(libs.plugins.maven.publish.vanniktech)
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    inputs.dir("../../../tests/conformance/fixtures")
    // AutomationValidatorSpec validates the recipes' model.
    inputs.dir("../ttrp-graph/src/test/resources/fixtures/recipes/model")
    useJUnitPlatform()
    // Read by the tests where they stand, so a change of one is a reason to run again.
    inputs
        .dir(
            rootProject.file("packages/kotlin/ttr-parser/src/test/resources/automation"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rootProject.file("packages/md-catalog/src")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rootProject.file("packages/semantics/src/stock")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rootProject.file("packages/semantics/src/semantics-block")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(
            rootProject.file("packages/semantics/src/__tests__/fixtures"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    // Transitively re-exports the model types so semantics consumers see
    // Definition, SourceLocation, DiagnosticCode etc. without a second dep.
    api(project(":packages:kotlin:ttr-parser"))
    implementation(libs.slf4j.api)

    // Shared MD fixture home (S1-A1): resources + a tiny loader other arc modules reuse.
    testFixturesApi(project(":packages:kotlin:ttr-parser"))
    testFixturesImplementation(libs.slf4j.api)

    testImplementation(libs.bundles.kotest)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.ser.json)
    testImplementation(testFixtures(project(":packages:kotlin:ttr-semantics")))
}

ktlint {
    filter {
        exclude("**/generated/**")
        exclude { it.file.path.contains("/generated-src/antlr/") }
    }
}

// SV-P1 S4 — Maven Central (Central Portal) is the PUBLIC lane (RO-17). vanniktech
// owns the publication (adds the sources + javadoc jars Central requires) and the
// Central target; the GH Packages block below stays as the pre-release staging lane.
mavenPublishing {
    publishToMavenCentral()
    // Central requires signatures and the Central CI lane supplies the key
    // (ORG_GRADLE_PROJECT_signingInMemoryKey). Local builds + the GH Packages
    // staging lane don't sign — gate signAllPublications() on the key's presence
    // so it doesn't hard-fail those (it fails a non-SNAPSHOT version when unkeyed).
    if (providers.environmentVariable("ORG_GRADLE_PROJECT_signingInMemoryKey").isPresent ||
        providers.gradleProperty("signingInMemoryKey").isPresent
    ) {
        signAllPublications()
    }
    coordinates("org.tatrman", "ttr-semantics", version.toString())
    pom {
        name.set("TTR Semantics")
        description.set("Resolver, symbol table, validator, and stock vocab for the TTR (Tatrman) DSL.")
        inceptionYear.set("2025")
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
