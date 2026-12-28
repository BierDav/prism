import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipInputStream

// Overdub's prereleases are a Maven repository in a ZIP on GitHub Releases.
// Only stable versions go to Maven Central. The digest pins the plugin, the
// compiler and the runtime. Keep the CLI in .github/overdub-cli.sh at the
// same version, because updates and manifests share one format.
val version = "0.1.0-beta.5"
val digest = "c29bace18d7c4d63765118e61f6d826fd729168fdfd65722714b9ec497e685fb"
val repository = gradle.gradleUserHomeDir.resolve("caches/overdub/$digest")
if (!repository.isDirectory) {
    check(!gradle.startParameter.isOffline) { "Run Gradle online once to cache Overdub $version" }
    val url = URI("https://github.com/BierDav/overdub/releases/download/v$version/overdub-maven-$version.zip")
    val archive = url.toURL().openStream().use { it.readBytes() }
    check(MessageDigest.getInstance("SHA-256").digest(archive).toHexString() == digest) {
        "Unexpected Overdub archive"
    }
    repository.parentFile.mkdirs()
    val staging = Files.createTempDirectory(repository.parentFile.toPath(), "staging").toFile()
    try {
        ZipInputStream(archive.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.filterNot { it.isDirectory }.forEach { entry ->
                val file = staging.resolve(entry.name).normalize()
                check(file.startsWith(staging)) { "Unexpected path in the Overdub archive" }
                file.parentFile.mkdirs()
                file.outputStream().use { zip.copyTo(it) }
            }
        }
        // Another build can finish the same download first.
        check(staging.renameTo(repository) || repository.isDirectory) { "Cannot keep the Overdub repository" }
    } finally {
        staging.deleteRecursively()
    }
}
listOf(pluginManagement.repositories, dependencyResolutionManagement.repositories).forEach { repositories ->
    repositories.exclusiveContent {
        forRepository { repositories.maven { url = repository.toURI() } }
        filter { includeGroupByRegex("at[.]quickme[.]overdub([.].*)?") }
    }
}
// For overdub-ui/, which shows what the runtime does. The plugin adds the runtime to the apps itself.
dependencyResolutionManagement.versionCatalogs.create("overdubLibs") {
    library("runtime", "at.quickme.overdub", "overdub-runtime").version(version)
    library("dev", "at.quickme.overdub", "overdub-dev").version(version)
}
