plugins {
    kotlin("multiplatform")
    id("at.quickme.overdub")
}

overdub {
    release = "mac"
    releases = layout.buildDirectory.dir("overdub/releases")
    keep = """MacUpdates\.kt"""
}

kotlin {
    macosArm64 {
        binaries.framework {
            baseName = "PrismShared"
            isStatic = true
            export(project(":shared"))
            binaryOption("bundleId", "at.quickme.prism.shared")
            binaryOption("objcExportSuspendFunctionLaunchThreadRestriction", "none")
        }
        compilerOptions {
            if (providers.gradleProperty("overdub.mode").orNull != "off") {
                freeCompilerArgs.addAll("-P", "plugin:at.quickme.overdub.surface:libraries=off")
            }
        }
    }
    sourceSets.commonMain.dependencies {
        api(project(":shared"))
    }
}
