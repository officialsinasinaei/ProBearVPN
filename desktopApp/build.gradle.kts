import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        val jvmMain by getting {
            dependencies {
                implementation(project(":shared"))
                implementation(compose.desktop.currentOs)
                implementation(compose.material3)
                implementation(compose.materialIconsExtended)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.jetbrains.lifecycle.viewmodel.compose)
                implementation(libs.jna)
                implementation(libs.jna.platform)
            }
        }

        val jvmTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}

val syncBundledAssets by tasks.registering(Sync::class) {
    from(project.file("../app/src/main/assets"))
    into(project.layout.projectDirectory.dir("resources/common/assets"))
}

tasks.matching { it.name == "prepareAppResources" }.configureEach {
    dependsOn(syncBundledAssets)
}

compose.desktop {
    application {
        mainClass = "com.qorvhex.qobearvpn.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Exe, TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)
            packageName = "ProBearVPN"
            val rawVersion = (project.findProperty("packageVersion") as String?)?.trim().orEmpty()
            val numericVersion = rawVersion.substringBefore('-').substringBefore('+').ifBlank { "1.0.0" }
            packageVersion = numericVersion
            vendor = "Qorvhex"
            description = "ProBearVPN — Desktop VPN Client for Restricted Networks"
            includeAllModules = true
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))

            windows {
                iconFile.set(project.file("../packaging/windows/qobear.ico"))
                menuGroup = "ProBearVPN"
                upgradeUuid = "9a7e4f12-3b8c-4d6e-9f0a-1b2c3d4e5f60"
            }

            macOS {
                bundleID = "com.qorvhex.qobearvpn"
            }

            linux {
                packageName = "probearvpn"
            }
        }
    }
}
