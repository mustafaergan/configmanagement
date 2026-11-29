import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    kotlin("jvm")
    id("org.jetbrains.intellij.platform")
}

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    // Kotlin stdlib and Gson ship with the IDE; they are not bundled into the plugin.
    implementation(project(":core")) {
        exclude(group = "org.jetbrains.kotlin")
        exclude(group = "com.google.code.gson")
    }
    intellijPlatform {
        val localPath = providers.gradleProperty("platformLocalPath").orNull
        if (!localPath.isNullOrBlank() && file(localPath).isDirectory) {
            local(localPath)
        } else {
            intellijIdea(providers.gradleProperty("platformVersion"))
        }
        bundledPlugin("com.intellij.java")
        pluginVerifier()
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        apiVersion = KotlinVersion.KOTLIN_2_1
        languageVersion = KotlinVersion.KOTLIN_2_1
        // No bridge methods for interface defaults: otherwise implementing ToolWindowFactory "overrides" its
        // internal and deprecated default methods and the Plugin Verifier reports internal API usage.
        freeCompilerArgs.add("-jvm-default=no-compatibility")
    }
}

intellijPlatform {
    // Zip and sandbox folder name (configmanagement/, not plugin/).
    projectName = "configmanagement"
    buildSearchableOptions = false
    pluginConfiguration {
        ideaVersion {
            sinceBuild = providers.gradleProperty("sinceBuild")
            untilBuild = provider { null }
        }
        changeNotes = providers.gradleProperty("changeNotes")
    }
    pluginVerification {
        ides {
            // Oldest supported version + the local current IDE.
            create(IntelliJPlatformType.IntellijIdeaCommunity, providers.gradleProperty("verifyOldestVersion"))
            providers.gradleProperty("platformLocalPath").orNull
                ?.takeIf { file(it).exists() }
                ?.let { local(file(it)) }
        }
    }
    publishing {
        // Token: plugins.jetbrains.com > profile > My Tokens. Never stored in the repo; read from the environment.
        token = providers.environmentVariable("JETBRAINS_MARKETPLACE_TOKEN")
    }
}

// runIde opens a project on start: gradlew :plugin:runIde -PrunIdeProject=<path>
tasks.named<JavaExec>("runIde") {
    providers.gradleProperty("runIdeProject").orNull?.let { args(rootProject.file(it).absolutePath) }
}

tasks.named<Jar>("jar") { archiveBaseName = "configmanagement" }
