package at.quickme.prism.build

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.net.URI
import java.security.MessageDigest
import javax.inject.Inject

/** Sentry's static framework for the Mac, as its project releases it. */
abstract class FetchSentry : DefaultTask() {
    @get:Input abstract val version: Property<String>
    @get:Input abstract val sha256: Property<String>
    @get:OutputDirectory abstract val directory: DirectoryProperty
    @get:Inject abstract val files: FileSystemOperations

    @TaskAction fun fetch() {
        val url = URI("https://github.com/getsentry/sentry-cocoa/releases/download/${version.get()}/Sentry.xcframework.zip")
        val bytes = url.toURL().openStream().use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        check(digest == sha256.get()) { "Sentry ${version.get()} has the unexpected SHA-256 $digest" }
        val zip = temporaryDir.resolve("Sentry.xcframework.zip").apply { writeBytes(bytes) }
        val slice = "Sentry.xcframework/macos-arm64_arm64e_x86_64/"
        // Gradle drops the framework's symbolic links, so ditto unpacks it.
        val unpacked = temporaryDir.resolve("unpacked").apply { deleteRecursively() }
        val status = ProcessBuilder("/usr/bin/ditto", "-xk", zip.path, unpacked.path).inheritIO().start().waitFor()
        check(status == 0) { "ditto cannot unpack $zip" }
        files.delete { delete(directory) }
        directory.get().asFile.mkdirs()
        check(unpacked.resolve(slice + "Sentry.framework").renameTo(directory.get().asFile.resolve("Sentry.framework")))
    }
}
