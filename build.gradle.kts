plugins {
    kotlin("jvm") version "2.3.21" apply false
    id("org.jetbrains.intellij.platform") version "2.20.1" apply false
}

allprojects {
    group = "com.optona.configmanagement"
    version = providers.gradleProperty("pluginVersion").get()
}
