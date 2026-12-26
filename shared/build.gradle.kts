import at.quickme.prism.build.uniffi.generateBindings
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
}

val generated = layout.buildDirectory.dir("generated/rocky")
val bindings = tasks.register("bindings") {
    val root = rootDir.absolutePath
    val out = generated.get().asFile.toPath()
    // Cargo checks the inputs. The generator only replaces changed files.
    doLast {
        generateBindings(
            root, "rocky-prism-ffi", "rocky_prism_ffi", "prism-uniffi-bindgen",
            file("../rocky-prism-ffi/uniffi.toml").toPath(), listOf("-liconv", "-framework", "CoreFoundation"),
            out.resolve("common"), out.resolve("jvm"), out.resolve("native"), out.resolve("resources"),
            out.resolve("interop/rocky.def"),
        )
    }
}

fun bindingsDir(name: String) = files(generated.map { it.dir(name) }).builtBy(bindings)

kotlin {
    jvm { compilerOptions.jvmTarget = JvmTarget.JVM_17 }
    android {
        namespace = "at.quickme.prism.shared"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 31
        compilerOptions.jvmTarget = JvmTarget.JVM_17
    }
    macosArm64 {
        compilations.getByName("main").cinterops.create("rocky") {
            definitionFile.set(generated.map { it.file("interop/rocky.def") })
        }
    }
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
        allWarningsAsErrors = true
    }
    sourceSets {
        commonMain {
            kotlin.srcDirs("src", bindingsDir("common"))
            dependencies {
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
                kotlin.srcDirs("src@jvmAndAndroid", bindingsDir("jvm"))
                dependencies { implementation(libs.ktor.client.okhttp) }
            }
        }
        androidMain.dependencies { implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar") }
        jvmMain {
            resources.srcDir(bindingsDir("resources"))
            dependencies { implementation(libs.jna) }
        }
        macosArm64Main {
            kotlin.srcDirs("src@apple", bindingsDir("native"))
            dependencies { implementation(libs.ktor.client.darwin) }
        }
        jvmTest {
            kotlin.srcDirs("test", "test@jvm")
            dependencies { implementation(kotlin("test")) }
        }
    }
}

tasks.matching { it.name == "cinteropRockyMacosArm64" }.configureEach { dependsOn(bindings) }
