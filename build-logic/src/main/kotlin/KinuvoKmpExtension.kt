import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryExtension
import org.gradle.api.Project
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import javax.inject.Inject

/** The platforms of a Kotlin Multiplatform module: `kinuvo { jvm(); android(); ios(); web() }`. */
abstract class KinuvoKmpExtension @Inject constructor(private val project: Project) {
    private val kotlin get() = project.extensions.getByType<KotlinMultiplatformExtension>()

    fun jvm() {
        kotlin.jvm()
    }

    fun android() {
        project.pluginManager.apply("com.android.kotlin.multiplatform.library")
        kotlin.extensions.getByType<KotlinMultiplatformAndroidLibraryExtension>().apply {
            namespace = "dev.kinuvo." + project.path.removePrefix(":").replace(Regex("[^A-Za-z0-9:]"), "").replace(':', '.')
            compileSdk = ANDROID_COMPILE_SDK
            minSdk = ANDROID_MIN_SDK
        }
    }

    fun ios() {
        kotlin.iosArm64()
        kotlin.iosSimulatorArm64()
    }

    fun web() {
        kotlin.js { browser() }
        kotlin.wasmJs { browser() }
    }

    internal companion object {
        const val ANDROID_COMPILE_SDK = 36
        const val ANDROID_MIN_SDK = 26
    }
}
