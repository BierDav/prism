import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
    id("at.quickme.overdub")
}

overdub {
    // Signature handling and the update trust anchor ship with the host.
    keep = """SshSig\.kt|OverdubKey\.kt"""
}

kotlin {
    jvm { compilerOptions.jvmTarget = JvmTarget.JVM_17 }
    android {
        namespace = "at.quickme.prism.shared"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 31
        compilerOptions.jvmTarget = JvmTarget.JVM_17
    }
    macosArm64()
    compilerOptions {
        if (providers.gradleProperty("overdub.mode").orNull != "off") {
            freeCompilerArgs.addAll("-P", "plugin:at.quickme.overdub.surface:libraries=off")
        }
        freeCompilerArgs.add("-Xexpect-actual-classes")
        // The Overdub serialization template uses internal constructors and inline helpers.
        freeCompilerArgs.addAll("-Xwarning-level=ERROR_SUPPRESSION:disabled",
            "-Xwarning-level=USELESS_CAST:disabled", "-Xwarning-level=NOTHING_TO_INLINE:disabled")
        allWarningsAsErrors = true
    }
    sourceSets {
        commonMain {
            kotlin.srcDir("src")
            dependencies {
                api(project(":shared:bindings"))
                api(libs.coroutines.core)
                api(libs.serialization.json)
                api(libs.ktor.client.core)
                implementation(libs.ktor.client.contentNegotiation)
                implementation(libs.ktor.serialization.json)
                implementation(libs.atomicfu)
            }
        }
        for (name in listOf("jvmMain", "androidMain")) {
            named(name) {
                kotlin.srcDir("src@jvmAndAndroid")
                dependencies { implementation(libs.ktor.client.okhttp) }
            }
        }
        macosArm64Main {
            kotlin.srcDir("src@apple")
            dependencies { implementation(libs.ktor.client.darwin) }
        }
        jvmTest {
            kotlin.srcDirs("test", "test@jvm")
            dependencies { implementation(kotlin("test")) }
        }
    }
}

// Overdub 0.1.0 reselects variants using only the "overdub-data" usage.
// Leave one matching manifest, or Gradle will choose the JVM test target.
val device = providers.gradleProperty("prism.target").orElse("android")
configurations.configureEach {
    if (name.startsWith("overdub") && name.endsWith("Elements") &&
        !name.equals("overdub${device.get()}Elements", ignoreCase = true)) {
        outgoing.capability("prism:$name:1")
    }
}
