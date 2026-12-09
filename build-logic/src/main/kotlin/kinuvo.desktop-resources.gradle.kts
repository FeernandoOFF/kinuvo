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

val buildLocalVoice = rootProject.tasks.named("buildLocalVoice")
val buildMacSpeech = rootProject.tasks.named("buildMacSpeech")
val buildWindowsSpeech = rootProject.tasks.named("buildWindowsSpeech")
val buildMacApple = helper("buildMacApple", "build-mac-apple.sh", "plugins/apple-frameworks/native", "libKinuvoApple.dylib", mac)
val buildMacService = helper("buildMacService", "build-mac-service.sh", "apps/desktop/service", "libKinuvoService.dylib", mac)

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
    if (mac) {
        // Nucleus signs the app's libraries but not helper executables, which notarization rejects unsigned. The worker
        // loads the voice engine it downloads, which another team signed.
        val entitlements = root.file("apps/desktop/voice/entitlements.plist").asFile
        inputs.file(entitlements)
        val identity = providers.environmentVariable("KINUVO_MACOS_SIGN_IDENTITY")
        val keychain = providers.environmentVariable("KINUVO_MACOS_KEYCHAIN")
        inputs.property("signIdentity", identity.orElse(""))
        doLast {
            val id = identity.orNull ?: return@doLast
            (this as Sync).destinationDir.resolve("voice-worker").walk().filter { it.isFile && it.canExecute() }.forEach { binary ->
                val command = listOf("codesign", "--force", "--timestamp", "--options", "runtime", "--entitlements", entitlements.path, "--sign", id) +
                    keychain.orNull.let { if (it == null) emptyList() else listOf("--keychain", it) } + binary.path
                check(ProcessBuilder(command).inheritIO().start().waitFor() == 0) { "codesign failed for $binary" }
            }
        }
    }
}
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(stageDesktopResources) }
tasks.withType<JavaExec>().configureEach { dependsOn(stageDesktopResources) }
