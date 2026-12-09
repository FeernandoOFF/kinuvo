val platform = hostPlatform
val mac = hostOs == "macos"
val windows = hostOs == "windows"
val voiceSupported = mac || hostArch == "x64"
val root = rootProject.layout.projectDirectory
val nativeBuild = rootProject.layout.buildDirectory
// Windows process lookup tries System32 (the WSL stub) before PATH, so pick Git Bash from PATH explicitly.
val bash = if (!windows) "bash" else providers.environmentVariable("PATH").get().split(File.pathSeparator)
    .map { File(it, "bash.exe") }.firstOrNull { it.isFile && !it.path.contains("system32", ignoreCase = true) }?.path ?: "bash"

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
    commandLine(bash, root.file("scripts/build-local-voice.sh").asFile)
    inputs.file(root.file("scripts/build-local-voice.sh"))
    inputs.files(rootProject.fileTree("apps/desktop/voice"))
    inputs.property("platform", platform)
    outputs.dir(nativeBuild.dir("voice-worker"))
    val enabled = voiceSupported
    onlyIf { enabled }
}
val buildMacSpeech = helper("buildMacSpeech", "build-mac-speech.sh", "client/ui/native/macos", "libKinuvoSpeech.dylib", mac)
buildMacSpeech.configure { args("--skip-local-voice") }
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
