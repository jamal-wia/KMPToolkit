package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.Directory
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskProvider
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.DefaultCInteropSettings
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.konan.target.Family
import org.jetbrains.kotlin.konan.target.KonanTarget

/** The cinterop every shim is bound by. */
internal const val SWIFT_SHIM_CINTEROP: String = "swiftShim"

/** The Kotlin Gradle plugin half of [SwiftShimConventionPlugin]: a compile task and a cinterop per iOS target. */
internal fun Project.wireSwiftShim(extension: SwiftShimExtension) {
    extensions.configure<KotlinMultiplatformExtension> {
        targets.withType<KotlinNativeTarget>().configureEach {
            if (konanTarget.family == Family.IOS) wireSwiftShimTarget(this, extension)
        }
    }
}

private fun Project.wireSwiftShimTarget(target: KotlinNativeTarget, extension: SwiftShimExtension) {
    val (sdk: String, environment: String) = when (target.konanTarget) {
        KonanTarget.IOS_ARM64 -> "iphoneos" to ""
        KonanTarget.IOS_SIMULATOR_ARM64 -> "iphonesimulator" to "-simulator"
        else -> throw GradleException("kmptoolkit.swiftshim does not build for ${target.konanTarget}")
    }
    val output: Provider<Directory> = layout.buildDirectory.dir("swiftshim/${target.name}")
    val compile: TaskProvider<CompileSwiftShimTask> = tasks.register<CompileSwiftShimTask>(
        "compileSwiftShim" + target.name.replaceFirstChar(Char::uppercaseChar),
    ) {
        sources.from(extension.sourceDirectory.asFileTree.matching { include("**/*.swift") })
        moduleName.set(extension.moduleName)
        packageName.set(extension.packageName)
        this.sdk.set(sdk)
        triple.set(extension.deploymentTarget.map { "arm64-apple-ios$it$environment" })
        weakFrameworks.set(extension.weakFrameworks)
        frameworks.set(extension.frameworks)
        autolinkDisabledFrameworks.set(extension.autolinkDisabledFrameworks)
        pathPrefix.set(layout.projectDirectory)
        outputDirectory.set(output)
    }

    val cinterop: DefaultCInteropSettings = target.compilations.getByName("main").cinterops.create(SWIFT_SHIM_CINTEROP)
    cinterop.definitionFile.set(compile.flatMap { task -> task.outputDirectory.file(task.moduleName.map { "$it.def" }) })
    cinterop.includeDirs(output)
    cinterop.extraOpts("-libraryPath", output.get().asFile.absolutePath)
    // Already covered: the include directory makes the whole output, archive included, an input of cinterop (which does
    // not track what `staticLibraries` names). Stated so that moving the header elsewhere does not lose the archive.
    tasks.matching { it.name == cinterop.interopProcessingTaskName }.configureEach {
        inputs.files(compile).withPropertyName("swiftShim").withPathSensitivity(PathSensitivity.RELATIVE)
    }
}
