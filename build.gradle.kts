import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.intellij.platform")
}

group = "dev.edminecraft"
version = "0.1.0-SNAPSHOT"

val intellijPlatformVersion = providers.gradleProperty("intellijPlatformVersion")
    .orElse("2025.2.6.1")
val localIdePath = providers.gradleProperty("localIdePath").orNull

dependencies {
    implementation("com.google.code.gson:gson:2.11.0")

    intellijPlatform {
        if (localIdePath.isNullOrBlank()) {
            intellijIdeaCommunity(intellijPlatformVersion)
        } else {
            local(localIdePath)
        }
        testFramework(TestFrameworkType.Platform)
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "252"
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
