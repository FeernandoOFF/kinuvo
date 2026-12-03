import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryExtension
import org.gradle.api.Project
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.Framework
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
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
            compileSdk { version = release(ANDROID_COMPILE_SDK) { minorApiLevel = ANDROID_COMPILE_SDK_MINOR } }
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

    /** A browser app: the wasmJs target with an executable binary. */
    fun wasmJsApp() {
        kotlin.wasmJs {
            browser()
            binaries.executable()
        }
    }

    /** An iOS app: a static Kotlin framework (named `frameworkName`) that the Xcode project links. */
    fun iosApp(frameworkName: String, configure: Framework.() -> Unit = {}) {
        ios()
        kotlin.targets.withType<KotlinNativeTarget>().configureEach {
            binaries.framework {
                baseName = frameworkName
                isStatic = true
                configure()
            }
        }
    }

    internal companion object {
        const val ANDROID_COMPILE_SDK = 37
        const val ANDROID_COMPILE_SDK_MINOR = 1
        const val ANDROID_MIN_SDK = 26
    }
}
