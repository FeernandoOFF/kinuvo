import org.gradle.api.Project
import org.jetbrains.kotlin.gradle.plugin.KotlinSourceSet

/**
 * Keeps the source layout the repository used before the Gradle migration: `src` / `src@<fragment>` for main and `test` / `test@<fragment>`
 * for tests, instead of `src/<sourceSet>/kotlin`.
 */
internal fun KotlinSourceSet.useFlatLayout(project: Project) {
    val directory = flatDirectory(name) ?: return
    kotlin.setSrcDirs(listOf(project.layout.projectDirectory.dir(directory)))
    resources.setSrcDirs(emptyList<Any>())
    if (name == "commonMain") resources.srcDir(project.layout.projectDirectory.dir("resources"))
    if (name == "jvmTest") resources.srcDir(project.layout.projectDirectory.dir("testResources"))
}

internal fun flatDirectory(sourceSet: String): String? = when {
    sourceSet.endsWith("UnitTest") || sourceSet.endsWith("InstrumentedTest") || sourceSet.endsWith("HostTest") -> null
    sourceSet.endsWith("Main") -> sourceSet.removeSuffix("Main").let { if (it == "common") "src" else "src@$it" }
    sourceSet.endsWith("Test") -> sourceSet.removeSuffix("Test").let { if (it == "common") "test" else "test@$it" }
    else -> null
}

/** Fails the build when a flat-layout directory has no source set, so no code silently drops out of the build. */
internal fun Project.checkFlatLayout(sourceSetNames: Collection<String>) {
    val known = sourceSetNames.mapNotNull(::flatDirectory).toSet()
    val orphans = projectDir.listFiles().orEmpty()
        .filter { it.isDirectory && (it.name.startsWith("src@") || it.name.startsWith("test@")) && it.name !in known }
    check(orphans.isEmpty()) { "$path: no source set for ${orphans.joinToString { it.name }}; known: $known" }
}
