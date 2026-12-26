plugins {
    id("com.android.library")
    kotlin("plugin.compose")
}

android {
    namespace = "com.swmansion.enriched.markdown"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig { minSdk = 31 }
    buildFeatures { compose = true }
    sourceSets["main"].kotlin.directories.add("src")
}

dependencies {
    api(libs.androidx.core)
    implementation(libs.androidx.customview)
    implementation(libs.coroutines.android)
    implementation(libs.compose.runtime)
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.material3)
    implementation(libs.okhttp)
    implementation(libs.ratex.android)
}
