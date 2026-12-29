package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property

/**
 * The `swiftShim { }` block of a module that applies `kmptoolkit.swiftshim`. [moduleName] and [packageName] have no
 * default: the first names the Swift module (keep it unique, its Objective-C classes share one namespace in the
 * consumer's app), the second the Kotlin package of the generated declarations.
 */
public abstract class SwiftShimExtension {
    public abstract val moduleName: Property<String>
    public abstract val packageName: Property<String>

    /** Directory of the `.swift` files; `src/iosMain/swift` by default. */
    public abstract val sourceDirectory: DirectoryProperty

    /** The lowest iOS the shim is compiled for; 15.0 by default, the minimum of Kotlin/Native. */
    public abstract val deploymentTarget: Property<String>

    /** Frameworks a consumer's binary must still load without, because an older iOS lacks them. */
    public abstract val weakFrameworks: ListProperty<String>

    /** Frameworks linked normally. */
    public abstract val frameworks: ListProperty<String>

    /**
     * Frameworks the Swift compiler must not ask the linker for. `SwiftUICore` by default: it is a private part of
     * SwiftUI that some Xcode versions auto-link and then refuse to link.
     */
    public abstract val autolinkDisabledFrameworks: ListProperty<String>
}

/**
 * `kmptoolkit.swiftshim` — embeds a module's own Swift code in its iOS klibs, for APIs Kotlin/Native cannot import
 * (pure Swift ones). For every iOS target of the module, `compileSwiftShim<Target>` ([CompileSwiftShimTask]) builds a
 * static archive and the header of its `@objc` declarations, and a cinterop named `swiftShim` binds the header and
 * carries the archive inside the klib, so a consumer adds nothing to their build.
 *
 * ```
 * plugins { id("kmptoolkit.library"); id("kmptoolkit.swiftshim") }
 *
 * swiftShim {
 *     moduleName.set("KMPTAlarmKitShim")
 *     packageName.set("io.github.jamal_wia.kmptoolkit.scheduler.ringing.shim")
 *     weakFrameworks.set(listOf("AlarmKit", "AppIntents", "ActivityKit"))
 *     frameworks.set(listOf("SwiftUI"))
 * }
 * ```
 *
 * Only a Mac compiles Swift. On another host the module still configures and `checkKotlinAbi` infers the iOS dump from
 * the committed one, exactly as for the cinterops of `kmptoolkit-core`. The module's `kotlin { }` block declares the
 * iOS targets, in either order with this plugin.
 */
public class SwiftShimConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        val extension: SwiftShimExtension = target.extensions.create("swiftShim", SwiftShimExtension::class.java)
        extension.sourceDirectory.convention(target.layout.projectDirectory.dir("src/iosMain/swift"))
        extension.deploymentTarget.convention("15.0")
        extension.weakFrameworks.convention(emptyList())
        extension.frameworks.convention(emptyList())
        extension.autolinkDisabledFrameworks.convention(listOf("SwiftUICore"))
        // The Kotlin Gradle plugin types stay out of this class, so it loads without them.
        target.pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") { target.wireSwiftShim(extension) }
    }
}
