import org.gradle.api.artifacts.transform.CacheableTransform
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Drops litertlm-jvm's engine JNI (and its now-stale signature); every other jar passes through untouched. */
@CacheableTransform
abstract class StripLitertJni : TransformAction<TransformParameters.None> {
    @get:InputArtifact @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val input: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val jar = input.get().asFile
        if (!jar.name.startsWith("litertlm-jvm-")) {
            outputs.file(jar)
            return
        }
        val signature = Regex("""META-INF/[^/]+\.(SF|RSA|DSA|EC)""", RegexOption.IGNORE_CASE)
        ZipFile(jar).use { source ->
            ZipOutputStream(outputs.file(jar.name).outputStream()).use { out ->
                for (entry in source.entries()) {
                    if (entry.name.startsWith("com/google/ai/edge/litertlm/jni/") || signature.matches(entry.name)) continue
                    // Fixed times keep the output byte-identical across cache misses.
                    out.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                    source.getInputStream(entry).use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
        }
    }
}
