import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import javax.inject.Inject

abstract class PatchLaunchAgent @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputDirectory abstract val appBundle: DirectoryProperty
    @get:InputFile abstract val patchScript: RegularFileProperty
    @get:Input abstract val signingIdentity: Property<String>
    @get:Input @get:Optional abstract val keychain: Property<String>

    // Mutates Nucleus's output in place, so it must run whenever the producer is requested.
    @TaskAction fun patch() {
        val bundle = appBundle.get().asFile
        exec.exec { commandLine(patchScript.get().asFile, bundle) }
        // Nucleus signs inside createDistributable. Preserve its nested signatures and entitlements,
        // then replace the outer signature after patching the plist and before installer packaging.
        exec.exec {
            commandLine("/usr/bin/codesign", "--force", "--sign", signingIdentity.get(),
                "--preserve-metadata=entitlements,flags,runtime")
            if (signingIdentity.get() != "-") args("--timestamp")
            keychain.orNull?.let { args("--keychain", it) }
            args(bundle)
        }
    }
}
