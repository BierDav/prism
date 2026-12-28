package at.quickme.prism.build

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import javax.inject.Inject

/** One Swift file with C functions as a static library, for APIs that only Swift can call. */
@CacheableTask
abstract class CompileSwift : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NAME_ONLY) abstract val source: RegularFileProperty
    @get:Input abstract val target: Property<String>
    @get:Input abstract val compiler: Property<String>
    @get:OutputDirectory abstract val directory: DirectoryProperty
    @get:Inject abstract val processes: ExecOperations

    @TaskAction fun compile() {
        val name = source.get().asFile.nameWithoutExtension
        processes.exec {
            commandLine(
                "/usr/bin/xcrun", "--sdk", "macosx", "swiftc", "-O", "-swift-version", "5", "-target", target.get(),
                "-parse-as-library", "-module-name", "Prism$name", "-emit-library", "-static",
                "-o", directory.file("lib$name.a").get().asFile.path, source.get().asFile.path,
            )
        }
    }
}
