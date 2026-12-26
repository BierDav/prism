plugins {
    id("com.android.application")
}

val demo = rootProject.layout.buildDirectory.dir("live-audio-demo/app").get().asFile

android {
    namespace = "at.quickme.prism.assistant"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "at.quickme.prism.liveaudiodemo"
        minSdk = 31
        targetSdk = 36
        ndk { abiFilters += "arm64-v8a" }
    }
    sourceSets["main"].apply {
        manifest.srcFile("AndroidManifest.xml")
        kotlin.directories.add(demo.resolve("src").path)
        assets.directories.add(demo.resolve("assets").path)
        jniLibs.directories.add(demo.resolve("jniLibs").path)
    }
}

dependencies {
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
}
