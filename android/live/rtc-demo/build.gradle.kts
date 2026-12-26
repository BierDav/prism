plugins {
    id("com.android.application")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
}

val demo = rootProject.layout.buildDirectory.dir("live-rtc-demo/app").get().asFile

android {
    namespace = "at.quickme.prism.assistant"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "at.quickme.prism.liverecdemo"
        minSdk = 31
        targetSdk = 36
    }
    sourceSets["main"].apply {
        manifest.srcFile("AndroidManifest.xml")
        kotlin.directories.add(demo.resolve("src").path)
        assets.directories.add(demo.resolve("assets").path)
    }
}

dependencies {
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.compose.runtime)
    implementation("io.getstream:stream-webrtc-android:1.3.8")
}
