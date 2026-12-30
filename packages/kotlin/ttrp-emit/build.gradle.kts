// SPDX-License-Identifier: Apache-2.0
plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    `java-library`
    `maven-publish`
    alias(libs.plugins.maven.publish.vanniktech)
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
    // Golden-update workflow (GoldenSupport): `-DupdateGolden=true` rewrites goldens, then the
    // test fails asking for a clean re-run so the diff is reviewed. Propagate the flag into the
    // forked test JVM.
    systemProperty("updateGolden", System.getProperty("updateGolden") ?: "false")
    // Read by the tests where they stand, so a change of one is a reason to run again.
    inputs
        .dir(
            rootProject.file("packages/kotlin/ttrp-frontend/src/test/resources/recipes"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(
            rootProject.file("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    api(project(":packages:kotlin:ttrp-emit-spi"))
    api(project(":packages:kotlin:ttrp-graph"))
    // The translation core (island → RelNode → SQL / plan.v1). Brings ttr-plan-proto
    // (plan.v1 wire types) transitively via its `api` dep. Calcite arrives transitively
    // too but is NEVER imported here — all Calcite engagement lives behind the published
    // `Translator.unparseFromRelNode` boundary (NoCalciteOutsideFacadeTest guards this).
    api(project(":packages:kotlin:ttr-translator"))
    // ResolvedEngine/ResolvedWorld etc. — ttrp-graph keeps ttr-metadata `implementation`,
    // so the resolved-world types aren't transitive; emit reads engine type/version off them.
    implementation(project(":packages:kotlin:ttr-metadata"))
    // MD dot-path S4-A read lowering (MdPathLowering): the resolved CanonicalPath (ttr-md-resolver)
    // + its md2db physical bindings (ttr-semantics.md). Both ride in transitively via the
    // ttrp-frontend→ttr-md-resolver→ttr-semantics `api` chain, but declared directly since emit
    // imports them by name (§8 lowering is owned here, not in ttr-translator — MDS1/MDS5).
    implementation(project(":packages:kotlin:ttr-md-resolver"))
    implementation(project(":packages:kotlin:ttr-semantics"))
    // RunManifest (contracts §5) — the shared bundle wire contract, consumed by both ttrp-cli
    // (assembler) and ttrp-conform (strict reader); lives here to break the cli↔conform cycle.
    implementation(libs.kotlinx.ser.json)
    // The golden cases of a piece (org.tatrman.ttrp.cases): YAML 1.2, whose texts keep every character.
    implementation(libs.snakeyaml.engine)

    testImplementation(libs.bundles.kotest)
    testRuntimeOnly(libs.duckdb.jdbc) // Execute emitted quarter-label SQL and NULL behavior without a server.
    // PL-P0.S1 — validate the E-5 bundle-manifest v2 fixture against its JSON Schema (draft 2020-12).
    testImplementation(libs.json.schema.validator)
    testImplementation(testFixtures(project(":packages:kotlin:ttr-metadata")))
    // Shared MD arc fixtures (MdFixtures.salesBindings() — the md2db binding fixture, S4-A1).
    testImplementation(testFixtures(project(":packages:kotlin:ttr-semantics")))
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
    coordinates("org.tatrman", "ttrp-emit", version.toString())
    pom {
        name.set("TTR-P Emit")
        description.set("island codegen, movement synthesis, bundle assembly for TTR-P")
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
