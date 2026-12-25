// SPDX-License-Identifier: Apache-2.0
plugins {
    base
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
    `java-library`
    `maven-publish`
    alias(libs.plugins.maven.publish.vanniktech)
}
kotlin { jvmToolchain(21) }
dependencies {
    api(project(":packages:kotlin:ttr-yaml"))
    implementation(project(":packages:kotlin:ttr-semantics"))
    // review-251 F5: renames.yaml is a list document, read as ttr-metadata reads it (YamlData takes mappings only).
    implementation(libs.snakeyaml.engine)
    testImplementation(libs.bundles.kotest)
    // S3.2b T1: the fan-out probe asserts on the loaded model; production stays metadata-free.
    testImplementation(project(":packages:kotlin:ttr-metadata"))
}
tasks.test {
    useJUnitPlatform()
    // The generated-document budget regression constructs 70,000 located records.
    maxHeapSize = "2g"
    inputs.dir("../../../tests/conformance/fixtures")
    inputs.dir("../../../tests/conformance/dialect/demo-cs-links/operands")
    inputs.file("../../grammar/schemas/profile.schema.json")
    inputs.file("build.gradle.kts")
    inputs.file(rootProject.file("settings.gradle.kts"))
    // Read by the tests where they stand, so a change of one is a reason to run again.
    inputs.dir(rootProject.file("tests/conformance/dialect")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .file(
            rootProject.file("tests/conformance/yaml-migration/pl-sugar.yaml"),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .file(
            rootProject.file(
                "packages/kotlin/ttr-metadata-cli/src/main/resources/org/tatrman/ttr/metadata/cli/diagnostic-codes.json",
            ),
        ).withPathSensitivity(PathSensitivity.RELATIVE)
}

mavenPublishing {
    publishToMavenCentral()
    if (providers.environmentVariable("ORG_GRADLE_PROJECT_signingInMemoryKey").isPresent ||
        providers.gradleProperty("signingInMemoryKey").isPresent
    ) {
        signAllPublications()
    }
    coordinates("org.tatrman", "ttr-profile", version.toString())
    pom {
        name.set("TTR Profiles")
        description.set(
            "Located profile loading, structural execution and canonical identity for the TTR modelling DSL",
        )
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

// Inspect the resolved production graph, so a transitive metadata edge also fails the direction check.
val runtimeProjects =
    configurations.runtimeClasspath.map { configuration ->
        configuration.incoming.resolutionResult.allComponents
            .mapNotNull {
                (it.id as? org.gradle.api.artifacts.component.ProjectComponentIdentifier)?.projectPath
            }.sorted()
            .joinToString(",")
    }
tasks.test {
    dependsOn(tasks.jar)
    inputs.file(tasks.jar.flatMap { it.archiveFile })
    inputs.property("runtimeProjects", runtimeProjects)
    systemProperty(
        "profile.jar",
        tasks.jar
            .flatMap { it.archiveFile }
            .get()
            .asFile.absolutePath,
    )
    doFirst { systemProperty("profile.runtimeProjects", runtimeProjects.get()) }
}
