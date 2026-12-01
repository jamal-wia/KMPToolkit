plugins {
    // JVM only: JavaFX Media is a desktop runtime. See build-logic's JvmLibraryConventionPlugin.
    id("kmptoolkit.library.jvm")
    id("kmptoolkit.publish")
}

kmptoolkitPublish {
    pomName.set("KMPToolkit Audio Player — JavaFX engine")
    pomDescription.set(
        "A desktop (JVM) playback engine for kmptoolkit-audio-player built on JavaFX Media: " +
            "createJavaFxAudioPlayer() returns the same AudioPlayer as on Android and iOS. This artifact " +
            "is MIT-licensed; OpenJFX is licensed GPL-2.0 with the Classpath Exception and is not a " +
            "dependency of it: the app adds the OpenJFX runtime jars for each OS it ships to, and runs " +
            "on JDK 25. The alternative desktop engine is kmptoolkit-audio-player-vlcj."
    )
}

/**
 * OpenJFX publishes its classes only in OS-specific jars (`-mac`, `-mac-aarch64`, `-linux`,
 * `-linux-aarch64`, `-win`) selected by a Maven profile Gradle cannot evaluate, so the
 * classifier-less coordinate resolves to an empty jar. The API is identical in every one of them,
 * so this module compiles against the build host's jars — as compileOnly, which never reaches the
 * published POM. What runs is whatever the consuming app puts on its classpath for its own target
 * OS; see docs/kmptoolkit-audio-player-javafx/02-getting-started.md.
 */
val hostJavaFxClassifier: String = run {
    val os: String = System.getProperty("os.name").lowercase()
    val arm: Boolean = System.getProperty("os.arch").let { it == "aarch64" || it == "arm64" }
    when {
        os.contains("mac") -> if (arm) "mac-aarch64" else "mac"
        os.contains("win") -> "win"
        else -> if (arm) "linux-aarch64" else "linux"
    }
}

fun openJfx(library: Provider<MinimalExternalModuleDependency>): String {
    val dependency: MinimalExternalModuleDependency = library.get()
    return "${dependency.module}:${dependency.versionConstraint.requiredVersion}:$hostJavaFxClassifier"
}

kotlin {
    // No Android, no iOS: this artifact exists only to put a desktop engine behind the audio module's jvm
    // target. Its runtime licence (GPL-2 + Classpath Exception, supplied by the app) therefore reaches only
    // an app that adds this artifact, never one that uses the audio module alone.
    sourceSets {
        jvmMain.dependencies {
            // api: createJavaFxAudioPlayer() returns AudioPlayer, and its config is the audio module's.
            api(project(":kmptoolkit-audio-player"))
            // implementation: the adapter and the JavaFX video engine are plumbing; no video type reaches the
            // consumer's compile classpath (docs/01-architecture.md, "Audio player"). No OpenJFX at compile time:
            // this module references no JavaFX type.
            implementation(project(":kmptoolkit-audio-player-video-bridge"))
            implementation(project(":kmptoolkit-video-player-javafx"))
            implementation(libs.kotlinx.coroutines.core)
        }
        jvmTest.dependencies {
            implementation(libs.junit)
            implementation(libs.kotlinx.coroutines.test)
            // Test scope only: the fake-versus-real differential runs one script through FakePlaybackEngine and
            // through the real engine.
            implementation(project(":kmptoolkit-audio-player-testing"))
            // The video modules' own types, for the failure-mapping table and the engine-level real-media tests.
            implementation(project(":kmptoolkit-video-player"))
            implementation(project(":kmptoolkit-video-player-testing"))
            // Not published; descriptor counting that also answers "cannot tell" on Windows.
            implementation(project(":test-support"))
            implementation(openJfx(libs.openjfx.base)) { isTransitive = false }
            implementation(openJfx(libs.openjfx.graphics)) { isTransitive = false }
            implementation(openJfx(libs.openjfx.media)) { isTransitive = false }
        }
    }
}

// `-Pjavafx.required=true` turns the real-engine tests' skip (no display, no OpenJFX) into a
// failure; see assumeJavaFxMedia() in the tests.
tasks.withType<Test>().configureEach {
    // OpenJFX 27 is compiled with --release 25 and cannot load on the build's own, older JDK.
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    systemProperty(
        "kmptoolkit.javafx.required",
        providers.gradleProperty("javafx.required").getOrElse("false"),
    )
    // A native crash inside OpenJFX's macOS media backend must end the worker without the macOS crash dialog:
    // OnError runs after hs_err is written and before abort(), and SIGKILL is not reported by ReportCrash. The
    // hs_err file goes to build/hs_err, not the module directory.
    val hsErrDir: String = File(layout.buildDirectory.get().asFile, "hs_err").absolutePath
    systemProperty("kmptoolkit.test.hsErrDir", hsErrDir)
    // A private temporary directory per task: tests that count files in java.io.tmpdir must not see the files of
    // other builds running on the same machine at the same time.
    val tmpDir: String = File(layout.buildDirectory.get().asFile, "tmp/${name}").absolutePath
    jvmArgs("-Djava.io.tmpdir=$tmpDir")
    // HotSpot falls back to the working directory when the ErrorFile directory does not exist.
    doFirst {
        File(hsErrDir).mkdirs()
        File(tmpDir).mkdirs()
    }
    jvmArgs(
        "-XX:OnError=kill -9 %p",
        "-XX:ErrorFile=" + File(hsErrDir, "hs_err_pid%p.log").path,
    )
}

// Test tiers (docs/kmptoolkit-audio-player-javafx/06-testing.md): `jvmTest` is the default gate (no display needed)
// and runs everything except the real-media classes below; `jvmRealMediaTest` runs exactly those. Both lists are
// explicit class names, never a pattern, so a new class cannot vanish from the gate by accident: it is in `jvmTest`
// until somebody writes its name into the real-media list.
val testPackage: String = "io.github.jamal_wia.kmptoolkit.audio.player.javafx"

val realMediaClasses: List<String> = listOf(
    "JavaFxAudioPlaybackRealMediaTest",
    "JavaFxAudioChurnRealMediaTest",
    "JavaFxAudioLoadTimeoutRealMediaTest",
    "JavaFxAudioFakeVersusRealMediaTest",
    "JavaFxAudioRealMediaBreakerR1Test",
    "JavaFxAudioSpeedResumeRealMediaAdvRm1Test",
    "JavaFxAudioEffectiveSpeedRealMediaAdvRm1Test",
    "JavaFxAudioEndOfTrackRealMediaAdvRm1Test",
    "JavaFxAudioLifecycleRealMediaAdvRm1Test",
    "JavaFxAudioProcessExitRealMediaAdvRm1Test",
    "JavaFxAudioSpeedHoldRateRealMediaAdvRm1Test",
    "JavaFxAudioMixedChurnRealMediaAdvRm1Test",
).map { "$testPackage.$it" }

/**
 * Fails the task before it starts when a name of [classNames] has no compiled class: a stale or misspelled name
 * would otherwise exclude nothing (jvmTest) or select nothing (jvmRealMediaTest) without a word, and Gradle's own
 * `isFailOnNoMatchingTests` only fires when no filter matches at all.
 */
fun Test.failOnStaleClassNames(classNames: List<String>) {
    val classDirs: FileCollection = testClassesDirs
    val taskPath: String = path
    doFirst {
        val stale: List<String> = classNames.filter { name: String ->
            val relative: String = name.replace('.', '/') + ".class"
            classDirs.files.none { dir: File -> File(dir, relative).isFile }
        }
        if (stale.isNotEmpty()) {
            throw GradleException("$taskPath: no compiled test class for $stale: fix the lists in the build file")
        }
    }
}

tasks.named<Test>("jvmTest") {
    description = "The default gate: every JVM test except the real-media classes (those need a display)."
    filter {
        realMediaClasses.forEach { name: String -> excludeTestsMatching(name) }
    }
    failOnStaleClassNames(realMediaClasses)
}

// Same classes and classpath as jvmTest; the JVM settings and the forwarded -P properties come from the
// `withType<Test>` blocks above and from the kmptoolkit.library.jvm convention. One fork, never wired into `check`:
// run it before a release and after a change to the JavaFX video engine, the bridge or this module.
tasks.register<Test>("jvmRealMediaTest") {
    group = "verification"
    description = "Real-media tier: WAV, M4A and MP3 through the real JavaFX decoder (needs a display)."
    val gate: Test = tasks.named<Test>("jvmTest").get()
    testClassesDirs = gate.testClassesDirs
    classpath = gate.classpath
    maxParallelForks = 1
    // Its verdict depends on the machine (the OS media stack), which no task input records: a cached or up-to-date
    // result would stand in for a run.
    doNotTrackState("Real-media tier: its verdict depends on the machine, never reuse an earlier result")
    filter {
        realMediaClasses.forEach { name: String -> includeTestsMatching(name) }
        isFailOnNoMatchingTests = true
    }
    failOnStaleClassNames(realMediaClasses)
}
