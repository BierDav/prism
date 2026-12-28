import at.quickme.prism.build.android.natives.buildNatives
import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
    id("at.quickme.overdub")
}

overdub {
    release = providers.gradleProperty("prism.versionCode").orElse("dev")
    // Server.kt is the shell server, a process of its own that never loads an
    // update. An update contains the whole app, and this class can't be in one.
    // The updater and the adb caller check must also stay in the installed APK.
    keep = """ProvisionProvider\.kt|PrismApplication\.kt|Updater\.kt|Server\.kt"""
}

abstract class NativeLibraries : DefaultTask() {
    @get:OutputDirectory abstract val jniLibs: DirectoryProperty
    @get:OutputDirectory abstract val sources: DirectoryProperty
    @get:Internal abstract val root: DirectoryProperty

    @TaskAction fun generate() {
        buildNatives(
            root.get().asFile.absolutePath, "rocky-prism-ffi", "rocky_prism_ffi",
            listOf("arm64-v8a", "armeabi-v7a"), listOf("arm64-v8a"),
            listOf("vendor/enriched-markdown prism_markdown", "android/live/echo prism_echo"),
            31, "29.0.14206865",
            listOf("0144580bd02f2447ecea07fdbafa8003d43e1a6ce5b49e433d8c04ad01232466 https://github.com/BierDav/prism/releases/download/android-prebuilts-v1/prism-android-prebuilts.zip"),
            temporaryDir.toPath().resolve("downloads"), jniLibs.get().asFile.toPath(), sources.get().asFile.toPath(),
        )
    }
}

val natives = tasks.register<NativeLibraries>("natives") {
    root = rootProject.layout.projectDirectory
    jniLibs = layout.buildDirectory.dir("native/jniLibs")
    sources = layout.buildDirectory.dir("native/java")
    outputs.upToDateWhen { false } // Cargo checks the inputs.
}

kotlin {
    android {
        namespace = "at.quickme.prism"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 31
        withJava()
        withHostTest {}
        androidResources.enable = true
        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
            optIn.addAll(
                "androidx.compose.material3.ExperimentalMaterial3Api",
                "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
                "androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi",
            )
            // Limit generated entry points to the standard APIs and library calls Prism uses.
            if (providers.gradleProperty("overdub.mode").orNull != "off") {
                freeCompilerArgs.addAll("-P", "plugin:at.quickme.overdub.surface:libraries=off")
            }
        }
    }
    sourceSets {
        androidMain {
            kotlin.srcDir("src")
            dependencies {
                implementation(project(":shared"))
                implementation(project(":overdub-ui"))
                // The assistant's Markdown (assistant/AssistantMarkdown.kt): the engine
                // T3's mobile app renders chat with, vendored.
                implementation(project(":enriched-markdown"))
                implementation(libs.coroutines.android)
                implementation(libs.activity.compose)
                implementation(libs.material3)
                // The main screen's navigation (Navigation 3) and its panes: list and
                // detail side by side where the window is wide enough (foldables, tablets,
                // TVs).
                implementation(libs.navigation3.ui)
                implementation(libs.adaptive.navigation3)
                implementation(libs.material.icons.core)
                implementation(libs.lifecycle.runtime.compose)
                implementation(libs.androidx.core)
                // Live as a call Telecom knows, its mute controllable from the Pixel Buds
                // (assistant/LiveTelecom.kt).
                implementation(libs.androidx.core.telecom)
                // The assistant's browser (assistant/Browser.kt): no X-Requested-With
                // header, as Chrome sends none.
                implementation(libs.androidx.webkit)
                // shared/'s engine for Ktor here, and its replica's JNA, for Android.
                implementation(libs.ktor.client.okhttp)
                // Live's echo canceller, using the same JNA AAR as shared/.
                implementation("net.java.dev.jna:jna:5.19.1@aar")
                // GPT-Live (assistant/LiveRtc.kt): Google's WebRTC, built for Android
                // by Stream (H.264 hardware encoding, the camera), for the gateway's
                // WebRTC relay.
                implementation("io.getstream:stream-webrtc-android:1.3.8")
                // The pages a thread showed (assistant/HtmlPage.kt) fetch their https
                // resources through it, each name and redirect checked.
                implementation(libs.okhttp)
                implementation(libs.serialization.json)
                // The assistant's harness (src/at/quickme/prism/assistant): JetBrains
                // Koog's agent core and its OpenAI-compatible chat client, over Koog's Ktor
                // HTTP client (on the app's OkHttp engine), for the gateway
                // (assistant_url).
                implementation(libs.koog.agents.core)
                implementation(libs.koog.openai.client)
                implementation(libs.koog.http.client.ktor)
                // Koog asks for older Ktor and coroutines modules than the app has; these
                // keep them at the app's versions.
                implementation(libs.ktor.client.logging)
                implementation(libs.ktor.server.core)
                implementation(libs.ktor.server.cio)
                implementation(libs.ktor.server.sse)
                implementation(libs.coroutines.jdk9)
                implementation(libs.coroutines.reactive)
                // The overlay's camera in the + menu (AssistCamera.kt): CameraX with its
                // Camera2 backend, bound to the overlay's lifecycle, its preview shown by
                // camera-compose's viewfinder; camera-extensions for the phone's own
                // processing (its Auto/HDR extension, where it has one).
                implementation(libs.camera.camera2)
                implementation(libs.camera.lifecycle)
                implementation(libs.camera.compose)
                implementation(libs.camera.extensions)
                implementation(libs.coroutines.guava)
                implementation(libs.guava)
                // The assistant's chat (assistant/a2ui): Google's A2UI renderer for
                // Jetpack Compose (a2ui.org). It asks for Compose 1.13.0-alpha03; these
                // keep Compose at 1.13.0, the release after it.
                implementation(libs.a2ui.compose.ui)
                implementation(libs.a2ui.compose.runtime)
                implementation(libs.compose.runtime)
                implementation(libs.compose.ui)
                implementation(libs.compose.foundation)
                // The owner's watch runs this same APK (src/at/quickme/prism/watch): the
                // Data Layer to and from the phone, and the watch's own screens.
                implementation(libs.play.services.wearable)
                implementation(libs.coroutines.play.services)
                // The map in the assistant's chat (assistant/a2ui/MapUi.kt).
                implementation(libs.play.services.maps)
                implementation(libs.wear.compose.material3)
                implementation(libs.wear.compose.foundation)
                implementation(libs.wear.input)
                implementation(libs.sentry.android)
                // The health data the owner shares (src/at/quickme/prism/healthdata).
                implementation(libs.health.connect)
                // The wake word (src/at/quickme/prism/wake/WakeModel.kt): LiteRT runs
                // openWakeWord's two shared models (assets/wake/). Only the phone's APK
                // keeps its libraries (variants.py).
                implementation(libs.litert)
            }
        }
        named("androidHostTest") {
            kotlin.srcDir("test")
            dependencies { implementation(kotlin("test")) }
        }
    }
}

extensions.getByType<KotlinMultiplatformAndroidComponentsExtension>().onVariants { variant ->
    variant.sources.res!!.addStaticSourceDirectory("res")
    variant.sources.assets!!.addStaticSourceDirectory("assets")
    variant.sources.java!!.addStaticSourceDirectory("src")
    variant.sources.java!!.addGeneratedSourceDirectory(natives, NativeLibraries::sources)
    variant.sources.jniLibs!!.addGeneratedSourceDirectory(natives, NativeLibraries::jniLibs)
}

tasks.withType<Test>().configureEach {
    doNotTrackState("Host tests read repository fixtures and can regenerate prompts with PRISM_WRITE_PROMPTS.")
}
