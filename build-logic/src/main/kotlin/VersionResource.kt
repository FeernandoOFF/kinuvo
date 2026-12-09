import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

abstract class VersionResource : DefaultTask() {
    @get:Input abstract val releaseVersion: Property<String>
    @get:OutputDirectory abstract val resourceDirectory: DirectoryProperty

    @TaskAction fun write() {
        resourceDirectory.file("kinuvo-version").get().asFile.apply {
            parentFile.mkdirs()
            if (releaseVersion.get().isEmpty()) delete() else writeText(releaseVersion.get())
        }
    }
}
