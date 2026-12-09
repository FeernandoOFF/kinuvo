import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.jvm.toolchain.JvmVendorSpec
import org.springframework.boot.gradle.tasks.bundling.BootJar

plugins {
    java
}

val root = rootProject.layout.projectDirectory
val dist = root.dir("dist")
val voiceSupported = hostOs == "macos" || hostArch == "x64"
val suppliedVoice = providers.gradleProperty("kinuvoVoiceWorkers").orElse(providers.environmentVariable("KINUVO_VOICE_WORKERS"))
val localVoice = rootProject.tasks.named("buildLocalVoice")
val packageJar = tasks.register<PackageServerJar>("packageJar") {
    group = "distribution"
    description = "Package the portable Server and CLI with the web app and native workers."
    bootJar.set(tasks.named<BootJar>("bootJar").flatMap { it.archiveFile })
    dependsOn(":apps:web:wasmJsBrowserDistribution")
    web.set(root.dir("apps/web/build/dist/wasmJs/productionExecutable"))
    tailcat.set(root.dir("libs/tailcat"))
    releaseVersion.set(providers.gradleProperty("kinuvoVersion").orElse("dev"))
    if (suppliedVoice.isPresent) voice.set(root.dir(suppliedVoice.get()).dir("server-voice"))
    else if (voiceSupported) {
        dependsOn(localVoice)
        voice.set(rootProject.layout.buildDirectory.dir("voice-worker"))
    }
    outputJar.set(dist.file("kinuvo.jar"))
}
val prebuilt = providers.gradleProperty("kinuvoJar")
val stageCli = tasks.register<StageCli>("stageCli") {
    if (prebuilt.isPresent) inputJar.set(root.file(prebuilt.get()))
    else inputJar.set(packageJar.flatMap { it.outputJar })
    tailcat.set(root.dir("libs/tailcat"))
    if (voiceSupported) {
        dependsOn(localVoice)
        voice.set(rootProject.layout.buildDirectory.dir("voice-worker"))
    }
    os.set(hostOs)
    arch.set(hostArch)
    destination.set(layout.buildDirectory.dir("cli/stage"))
}
val toolchains = extensions.getByType<JavaToolchainService>()
val linkCliRuntime = tasks.register<LinkCliRuntime>("linkCliRuntime") {
    launcher.set(toolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(25))
        vendor.set(JvmVendorSpec.JETBRAINS)
    })
    runtimeDirectory.set(layout.buildDirectory.dir("cli/runtime"))
}
val platform = hostPlatform
val windows = hostOs == "windows"
fun AbstractArchiveTask.cliContents() {
    group = "distribution"
    destinationDirectory.set(dist)
    archiveBaseName.set("kinuvo-$platform")
    archiveVersion.set("")
    from(stageCli) {
        into("kinuvo")
        useFileSystemPermissions()
    }
    from(linkCliRuntime) {
        into("kinuvo/runtime")
        useFileSystemPermissions()
    }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
val cliArchive = if (windows) tasks.register<Zip>("cliZip") { cliContents() }
else tasks.register<Tar>("cliTar") {
    cliContents()
    compression = Compression.GZIP
    archiveExtension.set("tar.gz")
}
tasks.register("packageCli") {
    group = "distribution"
    description = "Package the host CLI with a JBR 25 runtime; -PkinuvoJar accepts a prebuilt portable jar."
    dependsOn(cliArchive)
}
