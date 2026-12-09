import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.compiler)
    id("org.jetbrains.compose")
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":innertube"))
    implementation(project(":lrclib"))
    implementation(project(":kugou"))

    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)

    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.websockets)
    implementation(libs.ktor.serialization.json)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.content.negotiation)

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")

    val javafxVersion = "21.0.5"
    val osName = System.getProperty("os.name").lowercase()
    val javafxPlatform = when {
        osName.contains("win") -> "win"
        osName.contains("mac") -> "mac"
        else -> "linux"
    }
    implementation("org.openjfx:javafx-base:$javafxVersion:$javafxPlatform")
    implementation("org.openjfx:javafx-graphics:$javafxVersion:$javafxPlatform")
    implementation("org.openjfx:javafx-controls:$javafxVersion:$javafxPlatform")
    implementation("org.openjfx:javafx-media:$javafxVersion:$javafxPlatform")
}

compose.desktop {
    application {
        mainClass = "com.anmol.sangeet.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Exe, TargetFormat.Msi)
            packageName = "Sangeet"
            packageVersion = "1.0.0"
            description = "Sangeet - Ad-free YouTube Music & Jam Desktop App"
            vendor = "Anmol Srivastav"
            copyright = "GPL-3.0"

            modules("java.instrument", "java.logging", "java.net.http", "java.sql", "jdk.unsupported")

            windows {
                menuGroup = "Sangeet"
                shortcut = true
                dirChooser = true
                perUserInstall = true
                upgradeUuid = "7a1d5d40-9e3c-4f2b-8d5c-3e1a2b4c5d6e"
            }
        }
    }
}
