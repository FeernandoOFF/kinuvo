package kinuvo.protocol.schema

import java.io.File
import kotlin.system.exitProcess

/**
 * `generate <dir>` writes the schema files, `release <dir>` also records them as the released baseline, and `check <dir>` fails
 * on drift or on a break against the baseline. The baseline resets when the protocol or catalog major version changes.
 */
fun main(args: Array<String>) {
    val (mode, path) = args
    val problems = SchemaFiles(File(path), SchemaDocuments()).run(mode)
    if (problems.isNotEmpty()) {
        System.err.println(problems.joinToString("\n", postfix = "\nRun ./gradlew :protocol:generateSchemas and commit protocol/schema; see docs/contributing/protocol-schemas.md."))
        exitProcess(1)
    }
}

class SchemaFiles(private val dir: File, private val documents: SchemaDocuments) {
    /** What `released/` should hold: the existing baseline, or the current catalog on a release, a version change or no baseline. */
    fun expected(release: Boolean): Map<String, String> {
        val files = documents.files()
        val baseline = dir.resolve(SchemaDocuments.RELEASED).takeIf { it.isFile }?.readText()
        val previous = baseline?.let(SchemaDocuments::readSnapshot)
        val reset = release || previous == null || previous.protocolVersion != documents.snapshot.protocolVersion || previous.catalogMajor != documents.snapshot.catalogMajor
        return files + (SchemaDocuments.RELEASED to if (reset) files.getValue(SchemaDocuments.CATALOG) else baseline!!)
    }

    fun breaks(expected: Map<String, String>) =
        Compatibility.breaks(SchemaDocuments.readSnapshot(expected.getValue(SchemaDocuments.RELEASED)), documents.snapshot)

    fun run(mode: String): List<String> = when (mode) {
        "generate", "release" -> {
            val expected = expected(release = mode == "release")
            stale(expected).forEach { dir.resolve(it).delete() }
            expected.forEach { (name, text) -> dir.resolve(name).apply { parentFile.mkdirs() }.writeText(text) }
            breaks(expected).map { "Breaking change against the released schema: $it" }
        }
        "check" -> {
            val expected = expected(release = false)
            val drift = expected.filter { (name, text) -> dir.resolve(name).takeIf { it.isFile }?.readText() != text }.keys + stale(expected)
            drift.sorted().map { "Out of date: protocol/schema/$it" } + breaks(expected).map { "Breaking change against the released schema: $it" }
        }
        else -> error("Unknown mode '$mode'")
    }

    private fun stale(expected: Map<String, String>) =
        dir.walkTopDown().filter { it.isFile && !it.name.startsWith(".") }.map { it.relativeTo(dir).invariantSeparatorsPath }.filter { it !in expected }.toList()
}
