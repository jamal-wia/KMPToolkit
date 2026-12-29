package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.DefaultCInteropSettings
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.junit.Assume
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.Test as KotlinTest

/**
 * Requirements of `kmptoolkit.swiftshim` (work group 4 of the alarm clock plan): a cacheable task with declared inputs
 * that turns Swift sources into a static archive, its Objective-C header and a cinterop definition; a cinterop per iOS
 * target that embeds them; nothing compiled, and nothing failing, on a host that is not a Mac. The tests that run
 * `swiftc` are skipped off a Mac.
 */
class SwiftShimPluginTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    @KotlinTest
    fun `the definition names its files without paths and links weakly what an old iOS lacks`() {
        assertEquals(
            """
            language = Objective-C
            package = a.shim
            headers = Shim-Swift.h
            headerFilter = Shim-Swift.h
            staticLibraries = libShim.a
            linkerOpts = -weak_framework AlarmKit -weak_framework AppIntents -framework SwiftUI -L/usr/lib/swift

            """.trimIndent(),
            swiftShimDefinition("Shim", "a.shim", listOf("AlarmKit", "AppIntents"), listOf("SwiftUI")),
        )
    }

    @KotlinTest
    fun `every iOS target gets a compile task and a cinterop that runs after it and reads its output`() {
        val project: Project = ProjectBuilder.builder().withProjectDir(folder.newFolder("kmp")).build()
        // Applied before Kotlin and before the targets exist: the order in a build file must not matter.
        project.pluginManager.apply(SwiftShimConventionPlugin::class.java)
        project.pluginManager.apply("org.jetbrains.kotlin.multiplatform")
        val kotlin: KotlinMultiplatformExtension = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
        kotlin.iosArm64()
        kotlin.iosSimulatorArm64()
        kotlin.jvm()
        project.extensions.getByType(SwiftShimExtension::class.java).apply {
            moduleName.set("Shim")
            packageName.set("a.shim")
        }
        (project as ProjectInternal).evaluate()

        val expected: Map<String, Pair<String, String>> = mapOf(
            "iosArm64" to ("iphoneos" to "arm64-apple-ios15.0"),
            "iosSimulatorArm64" to ("iphonesimulator" to "arm64-apple-ios15.0-simulator"),
        )
        assertEquals(
            expected.keys.map { "compileSwiftShim" + it.replaceFirstChar(Char::uppercaseChar) }.toSet(),
            project.tasks.names.filter { it.startsWith("compileSwiftShim") }.toSet(),
        )
        expected.forEach { (name: String, values: Pair<String, String>) ->
            val task: CompileSwiftShimTask = project.tasks
                .getByName("compileSwiftShim" + name.replaceFirstChar(Char::uppercaseChar)) as CompileSwiftShimTask
            assertEquals(values.first, task.sdk.get())
            assertEquals(values.second, task.triple.get())
            assertEquals(listOf("SwiftUICore"), task.autolinkDisabledFrameworks.get())

            val target: KotlinNativeTarget = kotlin.targets.getByName(name) as KotlinNativeTarget
            val cinterop: DefaultCInteropSettings =
                target.compilations.getByName("main").cinterops.getByName(SWIFT_SHIM_CINTEROP)
            val output: File = task.outputDirectory.get().asFile
            assertEquals(File(output, "Shim.def"), cinterop.definitionFile.get().asFile)
            val interop = project.tasks.getByName(cinterop.interopProcessingTaskName)
            assertTrue(task in interop.taskDependencies.getDependencies(interop), "$name: cinterop runs after swiftc")
            // The definition holds names only: these two are how cinterop finds the header and the archive.
            assertTrue(output in cinterop.includeDirs.allHeadersDirs.files, "$name: the header's directory")
            assertEquals(listOf("-libraryPath", output.absolutePath), cinterop.extraOpts)
        }
    }

    @KotlinTest
    fun `a host that is not a Mac skips the task without asking for Xcode`() {
        val root: File = fixture("elsewhere", hostOsName = "Windows 11")

        val result: BuildResult = run(root, "shim")

        assertEquals(TaskOutcome.SKIPPED, result.task(":shim")?.outcome, result.output)
        assertFalse(File(root, "build/shim").resolve("libShim.a").exists())
    }

    @KotlinTest
    fun `a Mac builds the archive, the header and the definition and records no path of the checkout`() {
        assumeSwift()
        val root: File = fixture("first")

        assertEquals(TaskOutcome.SUCCESS, run(root, "shim").task(":shim")?.outcome)

        val output = File(root, "build/shim")
        assertEquals(listOf("Shim-Swift.h", "Shim.def", "libShim.a"), output.list().orEmpty().sorted())
        assertTrue("@interface KMPTProbe" in File(output, "Shim-Swift.h").readText())
        assertEquals(swiftShimDefinition("Shim", "a.shim", emptyList(), emptyList()), File(output, "Shim.def").readText())
        // The probe holds `fatalError`, `#file` and `#filePath`, which all put the source's path into the binary.
        assertTrue("Probe.swift" in File(output, "libShim.a").readText(Charsets.ISO_8859_1))
        output.listFiles().orEmpty().forEach { file: File ->
            assertFalse(root.name + "/src" in file.readText(Charsets.ISO_8859_1), "${file.name} records the checkout")
        }
    }

    @KotlinTest
    fun `two checkouts compiled separately give the same archive`() {
        assumeSwift()
        val first: File = fixture("first")
        val second: File = fixture("second")

        assertEquals(TaskOutcome.SUCCESS, run(first, "shim", "--no-build-cache").task(":shim")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, run(second, "shim", "--no-build-cache").task(":shim")?.outcome)

        assertContentEquals(File(first, ARCHIVE).readBytes(), File(second, ARCHIVE).readBytes())
    }

    @KotlinTest
    fun `an Xcode that cannot be asked for its version fails the build with its own reason`() {
        assumeSwift()
        val root: File = fixture("broken", sdk = "nosuchsdk")

        val result: BuildResult = runner(root, "shim").buildAndFail()

        assertTrue("xcode-select" in result.output, result.output)
        assertTrue("SDK \"nosuchsdk\" cannot be located" in result.output, result.output)
    }

    @KotlinTest
    fun `the output is reused until a source changes, also by another checkout through the build cache`() {
        assumeSwift()
        val first: File = fixture("first")
        val second: File = fixture("second")

        assertEquals(TaskOutcome.SUCCESS, run(first, "shim", "--build-cache").task(":shim")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, run(first, "shim", "--build-cache").task(":shim")?.outcome)
        assertEquals(TaskOutcome.FROM_CACHE, run(second, "shim", "--build-cache").task(":shim")?.outcome)

        File(second, "src/Probe.swift").appendText("@objc public class KMPTSecond: NSObject {}\n")
        assertEquals(TaskOutcome.SUCCESS, run(second, "shim", "--build-cache").task(":shim")?.outcome)
        assertTrue("KMPTSecond" in File(second, "build/shim/Shim-Swift.h").readText())
    }

    private fun assumeSwift() {
        Assume.assumeTrue("swiftc needs a Mac", isMacHost(System.getProperty("os.name")))
    }

    /** A build with the task alone, so that it needs neither the Kotlin plugin nor the network. */
    private fun fixture(name: String, hostOsName: String? = null, sdk: String = "iphonesimulator"): File {
        val root: File = folder.newFolder(name)
        val cache: String = File(folder.root, "build-cache").absolutePath.replace('\\', '/')
        File(root, "settings.gradle").writeText(
            "rootProject.name = 'fixture'\nbuildCache { local { directory = '$cache' } }\n",
        )
        File(root, "build.gradle").writeText(
            """
            plugins { id 'kmptoolkit.swiftshim' }
            tasks.register('shim', io.github.jamal_wia.kmptoolkit.buildlogic.CompileSwiftShimTask) {
                sources.from(fileTree('src'))
                moduleName = 'Shim'
                packageName = 'a.shim'
                sdk = '$sdk'
                triple = 'arm64-apple-ios15.0-simulator'
                weakFrameworks = []
                frameworks = []
                autolinkDisabledFrameworks = ['SwiftUICore']
                pathPrefix = layout.projectDirectory
                outputDirectory = layout.buildDirectory.dir('shim')
                ${if (hostOsName == null) "" else "hostOsName = '$hostOsName'"}
            }
            """.trimIndent() + "\n",
        )
        File(root, "src").mkdirs()
        File(root, "src/Probe.swift").writeText(
            "import Foundation\n@objc public class KMPTProbe: NSObject {\n" +
                "    @objc public func answer() -> Int { 42 }\n" +
                "    @objc public func trap() { fatalError(\"x\") }\n" +
                "    @objc public func file() -> String { #file }\n" +
                "    @objc public func filePath() -> String { #filePath }\n}\n",
        )
        return root
    }

    private fun run(root: File, vararg args: String): BuildResult = runner(root, *args).build()

    private fun runner(root: File, vararg args: String): GradleRunner = GradleRunner.create()
        .withProjectDir(root)
        .withTestKitDir(File(checkNotNull(System.getProperty("kmptoolkit.testKitDir"))))
        .withPluginClasspath()
        .withArguments(*args, "--console=plain")

    private companion object {
        const val ARCHIVE: String = "build/shim/libShim.a"
    }
}
