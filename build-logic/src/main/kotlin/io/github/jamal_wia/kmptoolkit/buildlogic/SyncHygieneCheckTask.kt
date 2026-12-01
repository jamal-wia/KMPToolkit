package io.github.jamal_wia.kmptoolkit.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register
import org.gradle.language.base.plugins.LifecycleBasePlugin

/**
 * `checkSyncHygiene` — runs [SyncHygieneScanner] over every `.kt` file under a module's
 * `src/<set>/kotlin` folders (main and test source sets alike) and compares the per-file counts with
 * the ratchet baseline `build-logic/sync-hygiene-baseline.txt`; it fails the build with one line per
 * difference. Registered by `kmptoolkit.library` and `kmptoolkit.library.jvm` (through the
 * `kmptoolkit.synchygiene` plugin, which every module with Kotlin sources applies) and attached to `check`, so it runs inside `./gradlew build`.
 *
 * Cacheable: the inputs are the source text (relative-path sensitive: the first path segment is the
 * source set) and the baseline file; the output is a report file, written whether or not the check
 * passes, whose lines are the module's CURRENT counts in baseline format.
 */
@CacheableTask
internal abstract class SyncHygieneCheckTask : DefaultTask() {

    /** The module's Kotlin sources, a tree rooted at the module's `src/` folder. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    /** The shared ratchet baseline (every module's lines; the task reads only its own). */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val baseline: RegularFileProperty

    /** The module's Gradle path, for the failure message. */
    @get:Input
    abstract val projectPath: Property<String>

    /** The module's folder relative to the repository root with `/` separators: the baseline key prefix. */
    @get:Input
    abstract val modulePath: Property<String>

    /** The module's current counts in baseline format, one line per file and rule; empty when there are no hits. */
    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun scan() {
        val files: MutableList<Pair<String, String>> = mutableListOf()
        sources.asFileTree.visit {
            if (!isDirectory && name.endsWith(".kt")) files += relativePath.pathString to file.readText()
        }
        // One call for the whole module: SH2 needs every file's cell-backed names (cross-file read-modify-write).
        val violations: List<SyncHygieneViolation> = SyncHygieneScanner.scanModule(files)
        val module: String = modulePath.get()
        val counts: Map<String, Int> = SyncHygieneScanner.counts(module, violations)
        report.get().asFile.apply {
            parentFile.mkdirs()
            val lines: List<String> = SyncHygieneScanner.baselineLines(counts)
            writeText(lines.joinToString(separator = "\n", postfix = if (lines.isEmpty()) "" else "\n"))
        }
        val (parsed: Map<String, Int>, malformed: List<String>) =
            SyncHygieneScanner.parseBaseline(baseline.get().asFile.readText())
        val problems: List<String> =
            violations.filter { it.rule == SyncHygieneScanner.SUPPRESSION_RULE }.map { it.toString() } +
                malformed +
                SyncHygieneScanner.ratchet(module, counts, parsed, violations)
        if (problems.isNotEmpty()) {
            throw GradleException(
                "checkSyncHygiene found ${problems.size} problem(s) in ${projectPath.get()} " +
                    "(paths relative to src/ unless they start with the module folder):\n" +
                    problems.joinToString("\n") { "  $it" } +
                    "\nUse a high-level tool (MutableStateFlow, Mutex, Channel), or document a low-level one with " +
                    "'// low-level-sync: <category> - <reason>'. See CONTRIBUTING.md, " +
                    "\"Synchronisation in production and test code\".",
            )
        }
    }
}

/** Registers `checkSyncHygiene` on this module and makes `check` depend on it. */
internal fun Project.registerSyncHygieneCheck() {
    val path: String = this.path
    val module: String = projectDir.relativeTo(rootDir).invariantSeparatorsPath
    val scan = tasks.register<SyncHygieneCheckTask>("checkSyncHygiene") {
        group = "verification"
        description = "Scans sources for @Volatile, volatile read-modify-write and undocumented low-level locks."
        sources.from(
            fileTree(layout.projectDirectory.dir("src")) {
                // `kotlin` folders, and `java` folders that hold .kt files (an Android application keeps them in src/main/java).
                include("*/kotlin/**/*.kt", "*/java/**/*.kt")
            },
        )
        baseline.set(isolated.rootProject.projectDirectory.file("build-logic/sync-hygiene-baseline.txt"))
        projectPath.set(path)
        modulePath.set(module)
        report.set(layout.buildDirectory.file("reports/sync-hygiene/report.txt"))
    }
    tasks.matching { it.name == "check" }.configureEach { dependsOn(scan) }
}

/**
 * `kmptoolkit.synchygiene` — registers `checkSyncHygiene` and attaches it to `check`. Both library convention
 * plugins apply it, and a module that applies neither (the `smoke-*` hosts, `sample`, `docs-samples`,
 * `storage-ios-harness`) applies it by id, so the rule reaches every module with Kotlin sources and not only
 * the published libraries. It also applies Gradle's lifecycle base plugin (a no-op where `check` exists),
 * so a host with no other plugin still has `check` and `build` and `./gradlew build` runs the scan.
 */
class SyncHygieneConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        target.pluginManager.apply(LifecycleBasePlugin::class.java)
        target.registerSyncHygieneCheck()
    }
}
