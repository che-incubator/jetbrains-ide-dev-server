plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.1.0"
    id("org.jetbrains.intellij.platform") version "2.10.1"
}

group = "io.github.che.integration"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

// Configure IntelliJ Platform Gradle Plugin
// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    intellijPlatform {
        create("IC", "2025.1.4.1")
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)

        // Add necessary plugin dependencies for compilation here, example:
        // bundledPlugin("com.intellij.java")
    }
    implementation("com.squareup.okhttp3:okhttp:5.5.0")
    // Direct use by DevfileTemplate; matches client-java transitive version (unpinned).
    implementation("org.yaml:snakeyaml:2.7")
    implementation("io.kubernetes:client-java:28.0.0")
    // Bundle the full Jackson stack. The IDE no longer exposes com.fasterxml.jackson.*
    // classes to third-party plugin classloaders: since 2026.x they live in
    // intellij.libraries.jackson.* content modules that are not visible unless declared,
    // so the plugin must carry its own (plugin classloaders ignore IDE-bundled library versions).
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.22.2")
    implementation(platform("io.netty:netty-bom:4.1.142.Final"))
    constraints {
        implementation("org.apache.httpcomponents.client5:httpclient5:5.6.4")
        implementation("com.google.guava:guava:33.7.2-jre")
    }
    testImplementation("io.mockk:mockk:1.13.13")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "251"
        }

        changeNotes = """
            Initial version
        """.trimIndent()
    }
}

tasks {
    // Set the JVM compatibility versions
    withType<JavaCompile> {
        sourceCompatibility = "21"
        targetCompatibility = "21"
    }

    // Use JUnit 5 for testing
    test {
        useJUnitPlatform()
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}
