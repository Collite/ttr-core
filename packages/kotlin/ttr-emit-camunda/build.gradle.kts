// SPDX-License-Identifier: Apache-2.0
// The process of a workflow as a BPMN file.
plugins {
    base
    alias(libs.plugins.kotlin.jvm)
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
    // Reviewed golden regeneration: ./gradlew … -DupdateGolden=true
    systemProperty("updateGolden", System.getProperty("updateGolden") ?: "false")
}

// The engine that runs workflows, inside the automation service.
val workflowEngine =
    configurations.create("workflowEngine") {
        isCanBeConsumed = false
        isCanBeResolved = true
        dependencies.add(project.dependencies.create("org.cibseven.bpm:cibseven-engine:3.0.0"))
        dependencies.add(project.dependencies.create("org.apache.groovy:groovy:5.0.3"))
        dependencies.add(project.dependencies.create("com.h2database:h2:2.3.232"))
        dependencies.add(project.dependencies.create("org.slf4j:slf4j-simple:2.0.17"))
    }

tasks.test {
    inputs.files(workflowEngine)
    doFirst { systemProperty("workflow.embedded.classpath", workflowEngine.asPath) }
    // The texts of the workflows whose processes the specs read and run.
    inputs.dir(project(":packages:kotlin:ttrp-graph").file("src/test/resources/fixtures/recipes/hero"))
}

dependencies {
    implementation(project(":packages:kotlin:ttrp-emit-spi"))
    testImplementation(project(":packages:kotlin:ttrp-emit"))
    testImplementation(libs.bundles.kotest)
}

mavenPublishing {
    publishToMavenCentral()
    if (providers.environmentVariable("ORG_GRADLE_PROJECT_signingInMemoryKey").isPresent ||
        providers.gradleProperty("signingInMemoryKey").isPresent
    ) {
        signAllPublications()
    }
    coordinates("org.tatrman", "ttr-emit-camunda", version.toString())
    pom {
        name.set("TTR-P Emit — camunda")
        description.set("The process of a TTR-P workflow as a BPMN file")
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
