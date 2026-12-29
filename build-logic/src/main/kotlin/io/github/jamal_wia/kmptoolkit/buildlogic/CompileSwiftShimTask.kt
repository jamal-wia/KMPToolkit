package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject

/** Only a Mac has `swiftc` with the Apple SDKs. */
internal fun isMacHost(osName: String): Boolean = osName.startsWith("Mac")

/**
 * The cinterop definition of a shim. Names only, no paths: it ends up in a published klib, so the header and the
 * archive are found through `-I` and `-libraryPath` on the cinterop command line.
 */
internal fun swiftShimDefinition(
    moduleName: String,
    packageName: String,
    weakFrameworks: List<String>,
    frameworks: List<String>,
): String {
    // /usr/lib/swift holds the OS Swift libraries the archive refers to; the Kotlin/Native linker does not search it.
    val linkerOpts: List<String> =
        weakFrameworks.map { "-weak_framework $it" } + frameworks.map { "-framework $it" } + "-L/usr/lib/swift"
    return """
        |language = Objective-C
        |package = $packageName
        |headers = $moduleName-Swift.h
        |headerFilter = $moduleName-Swift.h
        |staticLibraries = lib$moduleName.a
        |linkerOpts = ${linkerOpts.joinToString(" ")}
        |
    """.trimMargin()
}

/**
 * The Swift compiler and SDK build that `xcrun` resolves, as a task input: a new Xcode must not reuse the archive of
 * an old one. A [ValueSource], so that it is asked only when a task needs it and stays correct with the configuration
 * cache.
 */
internal abstract class XcodeToolchainValueSource @Inject constructor(
    private val exec: ExecOperations,
) : ValueSource<String, XcodeToolchainValueSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val sdk: Property<String>
        val hostOsName: Property<String>
    }

    override fun obtain(): String {
        if (!isMacHost(parameters.hostOsName.get())) return "no Apple toolchain on this host"
        return xcrun("swiftc", "--version") + xcrun("--show-sdk-build-version")
    }

    private fun xcrun(vararg args: String): String {
        val output = ByteArrayOutputStream()
        exec.exec {
            commandLine(listOf("xcrun", "--sdk", parameters.sdk.get()) + args)
            standardOutput = output
            // swiftc prints its driver version to stderr; it is noise here.
            errorOutput = ByteArrayOutputStream()
        }
        return output.toString(Charsets.UTF_8)
    }
}

/**
 * Compiles the Swift sources of a shim for one Apple target into a static archive, the Objective-C header of its
 * `@objc` declarations and the cinterop definition that embeds the archive in a klib. Skipped on a host that is not a
 * Mac, like the cinterop tasks that read its output.
 */
@CacheableTask
internal abstract class CompileSwiftShimTask @Inject constructor(
    private val exec: ExecOperations,
    providers: ProviderFactory,
) : DefaultTask() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input
    abstract val moduleName: Property<String>

    @get:Input
    abstract val packageName: Property<String>

    /** `iphoneos` or `iphonesimulator`. */
    @get:Input
    abstract val sdk: Property<String>

    /** The `-target` triple, deployment version included. */
    @get:Input
    abstract val triple: Property<String>

    @get:Input
    abstract val weakFrameworks: ListProperty<String>

    @get:Input
    abstract val frameworks: ListProperty<String>

    @get:Input
    abstract val autolinkDisabledFrameworks: ListProperty<String>

    @get:Input
    abstract val toolchain: Property<String>

    /** Replaced by `.` in every path the compiler records, so the archive does not depend on the checkout's location. */
    @get:Internal
    abstract val pathPrefix: DirectoryProperty

    @get:Internal
    abstract val hostOsName: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    init {
        hostOsName.convention(System.getProperty("os.name"))
        toolchain.convention(
            providers.of(XcodeToolchainValueSource::class.java) {
                parameters.sdk.set(this@CompileSwiftShimTask.sdk)
                parameters.hostOsName.set(this@CompileSwiftShimTask.hostOsName)
            },
        )
        onlyIf("Swift is compiled on a Mac only") { isMacHost((it as CompileSwiftShimTask).hostOsName.get()) }
    }

    @TaskAction
    fun compile() {
        val swift: List<File> = sources.files.map(File::getCanonicalFile).sortedBy(File::getPath)
        if (swift.isEmpty()) throw GradleException("$path: no Swift sources to compile")
        val output: File = outputDirectory.get().asFile
        output.deleteRecursively()
        output.mkdirs()
        val module: String = moduleName.get()
        val prefix: String = pathPrefix.get().asFile.canonicalPath

        val command: List<String> = buildList {
            addAll(listOf("xcrun", "--sdk", sdk.get(), "swiftc"))
            addAll(listOf("-emit-library", "-static", "-parse-as-library", "-O", "-whole-module-optimization"))
            addAll(listOf("-swift-version", "5"))
            // The Kotlin/Native linker has no Swift toolchain search path: with the compatibility libraries a dynamic
            // framework and a test binary fail to link (a static framework does not notice).
            addAll(listOf("-runtime-compatibility-version", "none"))
            addAll(listOf("-target", triple.get(), "-module-name", module))
            addAll(listOf("-emit-objc-header", "-emit-objc-header-path", File(output, "$module-Swift.h").path))
            addAll(listOf("-file-prefix-map", "$prefix=.", "-debug-prefix-map", "$prefix=."))
            autolinkDisabledFrameworks.get().forEach {
                addAll(listOf("-Xfrontend", "-disable-autolink-framework", "-Xfrontend", it))
            }
            swift.forEach { add(it.path) }
            addAll(listOf("-o", File(output, "lib$module.a").path))
        }
        exec.exec {
            commandLine(command)
            // No file timestamps in the archive: the same sources give the same bytes.
            environment("ZERO_AR_DATE", "1")
        }
        File(output, "$module.def").writeText(
            swiftShimDefinition(module, packageName.get(), weakFrameworks.get(), frameworks.get()),
        )
    }
}
