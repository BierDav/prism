// The Mac app: one native executable with Compose for its windows. install.sh
// puts it into Prism.app. -Pprism.live=true makes a development build that can
// follow `overdub dev` (overdub-ui/).
import at.quickme.prism.build.CompileSwift
import at.quickme.prism.build.FetchSentry
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
    id("at.quickme.overdub")
}

val sentryDirectory = layout.buildDirectory.dir("sentry")

overdub {
    release = "mac"
    // What starts the app and its updates ships with the app.
    keep = """Main\.kt|MacUpdates\.kt|SentrySupport\.kt|ComposeHost\.kt|TextInput\.kt"""
}

val fetchSentry = tasks.register<FetchSentry>("fetchSentry") {
    version = "9.36.1"
    sha256 = "feb1eb5c335015ad2011c9ea83ef5a9efb53ed2e6b2fcc02170005d9b2cec1ac"
    directory = sentryDirectory
}

val aesGcmDirectory = layout.buildDirectory.dir("aesgcm")
val compileAesGcm = tasks.register<CompileSwift>("compileAesGcm") {
    source = file("src/nativeInterop/AesGcm.swift")
    target = "arm64-apple-macosx26.0"
    compiler = providers.exec { commandLine("/usr/bin/xcrun", "swiftc", "--version") }.standardOutput.asText
    directory = aesGcmDirectory
}

// The compatibility libraries that Sentry's Swift links to.
val swiftLibraries = providers.exec { commandLine("/usr/bin/xcrun", "--find", "swiftc") }.standardOutput.asText
    .map { File(it.trim()).resolve("../../lib/swift/macosx").normalize().path }

kotlin {
    macosArm64 {
        binaries.executable(listOf(NativeBuildType.RELEASE, NativeBuildType.DEBUG)) {
            baseName = "Prism"
            entryPoint = "at.quickme.prism.mac.main"
            binaryOption("bundleId", "at.quickme.fleet.prism")
            // Sentry's static framework contains Swift.
            linkerOpts("-F", sentryDirectory.get().asFile.path, "-framework", "Sentry", "-lc++")
            linkerOpts("-L/usr/lib/swift", "-dead_strip")
            linkTaskProvider.configure {
                dependsOn(fetchSentry)
                // Only resolve Xcode's path when linking. Android CI configures this project on Linux.
                toolOptions.freeCompilerArgs.addAll(swiftLibraries.map { listOf("-linker-option", "-L$it") })
            }
        }
        compilations.getByName("main").cinterops.create("sentry") {
            definitionFile = file("src/nativeInterop/sentry.def")
            compilerOpts("-F", sentryDirectory.get().asFile.path)
            tasks.named(interopProcessingTaskName) { dependsOn(fetchSentry) }
        }
        compilations.getByName("main").cinterops.create("aesgcm") {
            definitionFile = file("src/nativeInterop/aesgcm.def")
            extraOpts("-libraryPath", aesGcmDirectory.get().asFile.path, "-staticLibrary", "libAesGcm.a")
            tasks.named(interopProcessingTaskName) {
                dependsOn(compileAesGcm)
                inputs.dir(aesGcmDirectory).withPropertyName("aesgcm")
            }
        }
        compilerOptions {
            if (providers.gradleProperty("overdub.mode").orNull != "off") {
                freeCompilerArgs.addAll("-P", "plugin:at.quickme.overdub.surface:libraries=off")
            }
        }
    }
    compilerOptions {
        optIn.addAll(
            "kotlinx.cinterop.BetaInteropApi",
            "kotlinx.cinterop.ExperimentalForeignApi",
            "kotlin.experimental.ExperimentalNativeApi",
            "kotlin.time.ExperimentalTime",
        )
    }
    sourceSets {
        macosMain {
            dependencies {
                implementation(project(":shared"))
                implementation(project(":overdub-ui"))
                implementation(libs.compose.mp.foundation)
                implementation(libs.compose.mp.material3)
                implementation(libs.compose.mp.ui)
            }
        }
    }
}
