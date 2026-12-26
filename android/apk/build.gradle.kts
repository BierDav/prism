// The APK packages the Android target of :android. Only that target has
// Kotlin sources, so the APK and the Overdub manifest share one compilation.
plugins { id("com.android.application") }

android {
    namespace = "at.quickme.prism.apk"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "at.quickme.prism"
        minSdk = 31
        targetSdk = 36
        versionCode = providers.gradleProperty("prism.versionCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("prism.versionName").getOrElse("dev")
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "../proguard-rules.pro")
        }
    }
    packaging.resources {
        excludes += listOf("META-INF/INDEX.LIST", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
}

dependencies { implementation(project(":android")) }
