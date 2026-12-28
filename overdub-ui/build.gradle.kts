// Overdub's page, its bar and the state behind them, for any Compose app. It
// knows nothing about Prism, because it will move to Overdub. The apps can't
// change it with an update (it doesn't have the plugin), so a bad update can't
// break the page that shows the way back.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    jvm { compilerOptions.jvmTarget = JvmTarget.JVM_21 }
    android {
        namespace = "at.quickme.overdub.ui"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 31
        compilerOptions.jvmTarget = JvmTarget.JVM_17
    }
    macosArm64()
    compilerOptions { allWarningsAsErrors = true }
    sourceSets {
        commonMain {
            dependencies {
                api(overdubLibs.runtime)
                implementation(overdubLibs.dev)
                api(libs.compose.mp.runtime)
                implementation(libs.compose.mp.foundation)
                implementation(libs.compose.mp.material3)
                implementation(libs.compose.mp.ui)
                implementation(libs.coroutines.core)
            }
        }
        for (name in listOf("jvmMain", "androidMain")) named(name) { kotlin.srcDir("src/jvmAndAndroidMain/kotlin") }
        androidMain { dependencies { implementation(libs.activity.compose) } }
        jvmTest { dependencies { implementation(kotlin("test")) } }
    }
}
