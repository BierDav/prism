pluginManagement {
    repositories {
        mavenCentral()
        google()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
    versionCatalogs { create("libs") { from(files("libs.versions.toml")) } }
}
rootProject.name = "prism"
include(":macos", ":shared", ":shared:bindings", ":android", ":apk", ":enriched-markdown")
project(":apk").projectDir = file("android/apk")
project(":enriched-markdown").projectDir = file("vendor/enriched-markdown")
for (demo in listOf("audio-demo", "rtc-demo")) {
    include(":$demo")
    project(":$demo").projectDir = file("android/live/$demo")
}
