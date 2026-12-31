package io.github.jamal_wia.kmptoolkit.buildlogic

import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/**
 * `kmptoolkit.composesdk` — raises a library's Android `compileSdk` to the minor release Compose UI 1.13 needs
 * (`compileSdk` + `composeCompileSdkMinor` of the version catalog), applied after `kmptoolkit.library`.
 *
 * The level a library is compiled with is the minimum its AAR metadata states to consumers, so only the modules that
 * bring Compose UI, directly or through another module, apply it (`kmptoolkit.compose` does). Every other module stays
 * on the plain `compileSdk`, where AGP's AAR metadata check fails the build as soon as a dependency needs more.
 */
class ComposeSdkConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            extensions.configure<KotlinMultiplatformExtension> {
                targets.withType<KotlinMultiplatformAndroidLibraryTarget>().configureEach {
                    compileSdk {
                        version = release(libs.intVersion("compileSdk")) {
                            minorApiLevel = libs.intVersion("composeCompileSdkMinor")
                        }
                    }
                }
            }
        }
    }
}
