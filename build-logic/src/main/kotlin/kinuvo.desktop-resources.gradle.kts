val platform = hostPlatform
val mac = hostOs == "macos"
val windows = hostOs == "windows"
val voiceSupported = mac || hostArch == "x64"
val root = rootProject.layout.projectDirectory
val nativeBuild = rootProject.layout.buildDirectory

fun helper(name: String, script: String, sources: String, output: String, enabled: Boolean) =
    tasks.register<Exec>(name) {
        workingDir = root.asFile
        commandLine(root.file("scripts/$script").asFile)
        inputs.file(root.file("scripts/$script"))
        inputs.files(rootProject.fileTree(sources))
        inputs.property("platform", platform)
        outputs.file(nativeBuild.file(output))
        onlyIf { enabled }
    }

val buildLocalVoice = tasks.register<Exec>("buildLocalVoice") {
    workingDir = root.asFile
    commandLine("bash", root.file("scripts/build-local-voice.sh").asFile)
    inputs.file(root.file("scripts/build-local-voice.sh"))
    inputs.files(rootProject.fileTree("apps/desktop/voice"))
    inputs.property("platform", platform)
    outputs.dir(nativeBuild.dir("voice-worker"))
    val enabled = voiceSupported
    onlyIf { enabled }
}
val buildMacSpeech = helper("buildMacSpeech", "build-mac-speech.sh", "client/ui/native/macos", "libKinuvoSpeech.dylib", mac)
buildMacSpeech.configure { args("--skip-local-voice") }
val buildMacApple = helper("buildMacApple", "build-mac-apple.sh", "plugins/apple-frameworks/native", "libKinuvoApple.dylib", mac)
val buildMacService = helper("buildMacService", "build-mac-service.sh", "apps/desktop/service", "libKinuvoService.dylib", mac)
val buildWindowsSpeech = tasks.register<Exec>("buildWindowsSpeech") {
    workingDir = root.asFile
    commandLine("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
        root.file("scripts/build-windows-speech.ps1").asFile, "-OutputPath", nativeBuild.file("KinuvoSpeech.exe").get().asFile)
    inputs.file(root.file("scripts/build-windows-speech.ps1"))
    inputs.files(rootProject.fileTree("apps/desktop/speech"))
    inputs.property("platform", platform)
    outputs.file(nativeBuild.file("KinuvoSpeech.exe"))
    val enabled = windows
    onlyIf { enabled }
}

val stageDesktopResources = tasks.register<Sync>("stageDesktopResources") {
    dependsOn(buildLocalVoice, buildMacSpeech, buildMacApple, buildMacService, buildWindowsSpeech)
    into(layout.buildDirectory.dir("desktop-resources/common"))
    val tailcat = when (hostOs) {
        "macos" -> "libKinuvoTailcat.dylib"
        "linux" -> "libKinuvoTailcat.so"
        else -> "KinuvoTailcat.dll"
    }
    if (!windows || hostArch == "x64") {
        val binary = root.file("libs/tailcat/prebuilt/$platform/$tailcat")
        inputs.file(binary)
        from(binary)
        from(root.file("libs/tailcat/LICENSE.tailcat"), root.file("libs/tailcat/LICENSE.tailpocket"))
    }
    if (voiceSupported) from(buildLocalVoice) { into("voice-worker") }
    if (mac) from(buildMacSpeech, buildMacApple, buildMacService)
    if (windows) from(buildWindowsSpeech)
}
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(stageDesktopResources) }
tasks.withType<JavaExec>().configureEach { dependsOn(stageDesktopResources) }
