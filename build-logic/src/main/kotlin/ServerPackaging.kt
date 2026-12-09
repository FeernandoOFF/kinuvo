import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.process.ExecOperations
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.inject.Inject

fun tailcatLibrary(os: String) = when (os) {
    "macos" -> "libKinuvoTailcat.dylib"
    "linux" -> "libKinuvoTailcat.so"
    else -> "KinuvoTailcat.dll"
}

private fun addTree(entries: MutableMap<String, ByteArray>, directory: File, prefix: String) {
    entries[prefix] = byteArrayOf()
    directory.walkTopDown().filter { it != directory }.forEach {
        val name = "$prefix${it.relativeTo(directory).invariantSeparatorsPath}"
        entries[if (it.isDirectory) "$name/" else name] = if (it.isDirectory) byteArrayOf() else it.readBytes()
    }
}

internal fun assembleJar(input: File, output: File, additions: Map<String, ByteArray>, os: String? = null, arch: String? = null) {
    output.parentFile.mkdirs()
    ZipFile(input).use { source ->
        ZipOutputStream(output.outputStream().buffered()).use { out ->
            for (entry in source.entries()) {
                if (entry.name in additions) continue
                if (os != null && entry.name.startsWith("BOOT-INF/classes/natives/") &&
                    Regex("""\.(so|dylib|dll)$""").containsMatchIn(entry.name) && !targetNative(entry.name, os, arch!!)) continue
                var bytes = source.getInputStream(entry).use { it.readBytes() }
                val copy = ZipEntry(entry)
                if (os != null && entry.name.startsWith("BOOT-INF/lib/") && entry.name.endsWith(".jar")) {
                    bytes = pruneNatives(bytes, os, arch!!)
                    copy.method = ZipEntry.STORED
                }
                out.writeEntry(copy, bytes)
            }
            for ((name, bytes) in additions) out.writeEntry(ZipEntry(name).apply { method = ZipEntry.DEFLATED }, bytes)
        }
    }
}

abstract class PackageServerJar : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val bootJar: RegularFileProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val web: DirectoryProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val tailcat: DirectoryProperty
    @get:Optional @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val voice: DirectoryProperty
    @get:Input abstract val releaseVersion: Property<String>
    @get:OutputFile abstract val outputJar: RegularFileProperty

    @TaskAction fun packageJar() {
        val additions = linkedMapOf("kinuvo-version" to releaseVersion.get().toByteArray())
        addTree(additions, web.get().asFile, "web/")
        additions["BOOT-INF/classes/natives/"] = byteArrayOf()
        for (platform in listOf("macos-arm64", "macos-x64", "linux-arm64", "linux-x64", "windows-x64")) {
            additions["BOOT-INF/classes/natives/$platform/"] = byteArrayOf()
            val name = "$platform/${tailcatLibrary(platform.substringBefore('-'))}"
            additions["BOOT-INF/classes/natives/$name"] = tailcat.file("prebuilt/$name").get().asFile.readBytes()
        }
        for (license in listOf("LICENSE.tailcat", "LICENSE.tailpocket")) {
            additions["BOOT-INF/classes/natives/$license"] = tailcat.file(license).get().asFile.readBytes()
        }
        voice.orNull?.asFile?.let { addTree(additions, it, "server-voice/") }
        assembleJar(bootJar.get().asFile, outputJar.get().asFile, additions)
    }
}

abstract class LinkCliRuntime : DefaultTask() {
    @get:Nested abstract val launcher: Property<JavaLauncher>
    @get:OutputDirectory abstract val runtimeDirectory: DirectoryProperty
    @get:Inject abstract val exec: ExecOperations

    @TaskAction fun link() {
        val output = runtimeDirectory.get().asFile
        output.deleteRecursively()
        val home = launcher.get().metadata.installationPath.asFile
        val jlink = home.resolve("bin/jlink${if (hostOs == "windows") ".exe" else ""}")
        exec.exec {
            commandLine(jlink, "--add-modules", "java.base,java.desktop,java.instrument,java.logging,java.management,jdk.management,java.naming,java.net.http,jdk.httpserver,jdk.unsupported,jdk.zipfs,jdk.charsets,jdk.localedata",
                "--strip-debug", "--no-header-files", "--no-man-pages", "--compress", "zip-0", "--include-locales", "en", "--output", output)
        }
        output.resolve("lib/fonts").deleteRecursively()
    }
}

abstract class StageCli : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val inputJar: RegularFileProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val tailcat: DirectoryProperty
    @get:Optional @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val voice: DirectoryProperty
    @get:Input abstract val os: Property<String>
    @get:Input abstract val arch: Property<String>
    @get:OutputDirectory abstract val destination: DirectoryProperty

    @TaskAction fun stage() {
        val root = destination.get().asFile
        root.deleteRecursively()
        root.resolve("bin").mkdirs()
        val additions = linkedMapOf<String, ByteArray>()
        voice.orNull?.asFile?.let { addTree(additions, it, "server-voice/") }
        assembleJar(inputJar.get().asFile, root.resolve("lib/kinuvo.jar"), additions, os.get(), arch.get())
        if (os.get() != "windows" || arch.get() == "x64") {
            val library = tailcatLibrary(os.get())
            tailcat.file("prebuilt/${os.get()}-${arch.get()}/$library").get().asFile.copyTo(root.resolve("lib/$library"))
            for (license in listOf("LICENSE.tailcat", "LICENSE.tailpocket")) tailcat.file(license).get().asFile.copyTo(root.resolve("lib/$license"))
        }
        val launcher = root.resolve("bin/kinuvo")
        launcher.writeText("""
            #!/bin/sh
            self=${'$'}0
            while [ -L "${'$'}self" ]; do
              link=${'$'}(readlink "${'$'}self")
              case ${'$'}link in /*) self=${'$'}link ;; *) self=${'$'}(dirname "${'$'}self")/${'$'}link ;; esac
            done
            home=${'$'}(cd "${'$'}(dirname "${'$'}self")/.." && pwd)
            exec "${'$'}home/runtime/bin/java" ${'$'}{KINUVO_JAVA_OPTS:-} -jar "${'$'}home/lib/kinuvo.jar" "${'$'}@"
        """.trimIndent() + "\n")
        launcher.setExecutable(true, false)
        if (os.get() == "windows") root.resolve("bin/kinuvo.cmd").writeText("@echo off\r\n\"%~dp0..\\runtime\\bin\\java.exe\" %KINUVO_JAVA_OPTS% -jar \"%~dp0..\\lib\\kinuvo.jar\" %*\r\n")
    }
}
