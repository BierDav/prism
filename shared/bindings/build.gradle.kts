// The generated UniFFI code must stay native. In particular Kotlin/Native
// requires a direct, unbound function reference for createCleaner.
import at.quickme.prism.build.uniffi.generateBindings
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    id("com.android.kotlin.multiplatform.library")
}

val generated = layout.buildDirectory.dir("generated/client")
val bindings = tasks.register("bindings") {
    val root = rootDir.absolutePath
    val out = generated.get().asFile.toPath()
    // Cargo checks the inputs. The generator only replaces changed files.
    doLast {
        generateBindings(
            root, "prism-client", "prism_client", "prism-uniffi-bindgen",
            rootProject.file("prism-client/uniffi.toml").toPath(), listOf("-liconv", "-framework", "CoreFoundation"),
            out.resolve("common"), out.resolve("jvm"), out.resolve("native"), out.resolve("resources"),
            out.resolve("interop/client.def"),
        )
    }
}

fun bindingsDir(name: String) = files(generated.map { it.dir(name) }).builtBy(bindings)

kotlin {
    jvm { compilerOptions.jvmTarget = JvmTarget.JVM_17 }
    android {
        namespace = "at.quickme.prism.client"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 31
        compilerOptions.jvmTarget = JvmTarget.JVM_17
    }
    macosArm64 {
        compilations.getByName("main").cinterops.create("client") {
            definitionFile.set(generated.map { it.file("interop/client.def") })
        }
    }
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
        allWarningsAsErrors = true
    }
    sourceSets {
        commonMain {
            kotlin.srcDir(bindingsDir("common"))
            dependencies {
                implementation(libs.coroutines.core)
                implementation(libs.atomicfu)
            }
        }
        androidMain {
            kotlin.srcDir(bindingsDir("jvm"))
            dependencies { implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar") }
        }
        jvmMain {
            kotlin.srcDir(bindingsDir("jvm"))
            resources.srcDir(bindingsDir("resources"))
            dependencies { implementation(libs.jna) }
        }
        macosArm64Main { kotlin.srcDir(bindingsDir("native")) }
    }
}

tasks.matching { it.name == "cinteropClientMacosArm64" }.configureEach { dependsOn(bindings) }
