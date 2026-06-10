import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.intellij.platform")
}

group = "dev.edminecraft"
version = "0.1.0-SNAPSHOT"

val localIdePath = providers.gradleProperty("localIdePath")
    .orElse("C:/Program Files/JetBrains/IntelliJ IDEA 2025.3.1.1")

dependencies {
    implementation("com.google.code.gson:gson:2.11.0")

    intellijPlatform {
        local(localIdePath)
        testFramework(TestFrameworkType.Platform)
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "253"
        }
        changeNotes = """
            Initial development preview with a Minecraft server tool window.
        """.trimIndent()
    }
}

tasks {
    withType<JavaCompile> {
        sourceCompatibility = "17"
        targetCompatibility = "17"
        options.encoding = "UTF-8"
        options.compilerArgs.add("-Xlint:deprecation")
    }
}
