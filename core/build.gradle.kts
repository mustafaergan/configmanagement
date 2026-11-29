import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    kotlin("jvm")
    application
}

repositories { mavenCentral() }

dependencies {
    implementation(kotlin("stdlib"))
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(21)
    // The oldest supported IDE (2025.1) bundles Kotlin 2.1: do not use newer stdlib API.
    compilerOptions {
        apiVersion = KotlinVersion.KOTLIN_2_1
        languageVersion = KotlinVersion.KOTLIN_2_1
    }
}

application {
    mainClass.set("com.optona.configmanagement.core.CliKt")
    applicationName = "mydebug-config"
}

tasks.jar { archiveBaseName = "configmanagement-core" }

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed", "skipped") }
}
