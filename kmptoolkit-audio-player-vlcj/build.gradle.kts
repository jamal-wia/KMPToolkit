plugins {
    // JVM only: libVLC is a desktop runtime. See build-logic's JvmLibraryConventionPlugin.
    id("kmptoolkit.library.jvm")
    id("kmptoolkit.publish")
}

kmptoolkitPublish {
    pomName.set("KMPToolkit Audio Player — VLCJ engine")
    pomDescription.set(
        "A desktop (JVM) playback engine for kmptoolkit-audio-player built on VLCJ and libVLC: " +
            "createVlcjAudioPlayer() returns the same AudioPlayer as on Android and iOS and plays any " +
            "format VLC plays. This artifact is MIT-licensed, but it depends on VLCJ, which is GPL-3.0: " +
            "an application that ships it takes on the GPL-3.0 obligations (or needs a commercial VLCJ " +
            "licence from Caprica). Requires VLC 3.x (libvlc) installed on the machine, or bundled with " +
            "the application and matching the JVM's CPU architecture, and runs on JDK 21. The alternative " +
            "desktop engine is kmptoolkit-audio-player-javafx."
    )
}

kotlin {
    // No Android, no iOS: this artifact exists only to put a desktop engine behind the audio module's jvm
    // target. Its runtime licence (VLCJ, GPL-3) therefore reaches only an app that adds this artifact, never one
    // that uses the audio module alone.
    sourceSets {
        jvmMain.dependencies {
            // api: createVlcjAudioPlayer() returns AudioPlayer, and its config is the audio module's.
            api(project(":kmptoolkit-audio-player"))
            // implementation: the adapter and the VLCJ video engine are plumbing; no video type and no VLCJ type
            // reaches the consumer's compile classpath (docs/01-architecture.md, "Audio player"). This module
            // references no VLCJ type itself.
            implementation(project(":kmptoolkit-audio-player-video-bridge"))
            implementation(project(":kmptoolkit-video-player-vlcj"))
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
            // Not published; which file names the host can hold.
            implementation(project(":test-support"))
        }
    }
}

// `-Pvlc.required=true` turns the real-engine tests' skip (no libvlc matching the JVM) into a failure, so a machine
// meant to run the real-media tier cannot pass by skipping all of it; see assumeVlc() in the tests.
tasks.withType<Test>().configureEach {
    // Same as kmptoolkit-video-player-vlcj: the engine's own tests read the JDK's DeleteOnExitHook by reflection.
    jvmArgs("--add-opens", "java.base/java.io=ALL-UNNAMED")
    systemProperty(
        "kmptoolkit.vlc.required",
        providers.gradleProperty("vlc.required").getOrElse("false"),
    )
    // A native crash inside libVLC must end the worker without the macOS crash dialog: OnError runs after hs_err is
    // written and before abort(), and SIGKILL is not reported by ReportCrash. The hs_err file goes to build/hs_err.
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

// libVLC initialised by two test JVMs at the same moment wedged one of them for good on Windows (a whole-project run with
// the video engine's tests beside these: the JVM stopped in its first libVLC call and answered neither jstack nor jcmd).
// The video engine's own tests load libVLC too, so these run after them whenever both are in one build.
tasks.withType<Test>().configureEach {
    mustRunAfter(":kmptoolkit-video-player-vlcj:jvmTest")
}

// Test tiers (docs/kmptoolkit-audio-player-vlcj/06-testing.md): `jvmTest` is the default gate (no VLC needed) and runs
// everything except the real-media classes below; `jvmRealMediaTest` runs exactly those. Both lists are explicit class
// names, never a pattern, so a new class cannot vanish from the gate by accident: it is in `jvmTest` until somebody
// writes its name into the real-media list.
val testPackage: String = "io.github.jamal_wia.kmptoolkit.audio.player.vlcj"

val realMediaClasses: List<String> = listOf(
    "VlcAudioPlaybackRealMediaTest",
    "VlcAudioChurnRealMediaTest",
    "VlcAudioLoadTimeoutRealMediaTest",
    "VlcAudioFakeVersusRealMediaTest",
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
    description = "The default gate: every JVM test except the real-media classes (those need a libvlc matching the JVM)."
    filter {
        realMediaClasses.forEach { name: String -> excludeTestsMatching(name) }
    }
    failOnStaleClassNames(realMediaClasses)
}

// Same classes and classpath as jvmTest; the JVM settings and the forwarded -P properties come from the
// `withType<Test>` blocks above and from the kmptoolkit.library.jvm convention. One fork, never wired into `check`:
// run it before a release and after a change to the VLCJ video engine, the bridge or this module. Without a libvlc
// that matches the JVM's architecture every test skips (and the task is green); `-Pvlc.required=true` makes a skip a
// failure.
tasks.register<Test>("jvmRealMediaTest") {
    group = "verification"
    description = "Real-media tier: WAV, M4A and MP3 through the real libVLC (skips without a libvlc matching the JVM)."
    val gate: Test = tasks.named<Test>("jvmTest").get()
    testClassesDirs = gate.testClassesDirs
    classpath = gate.classpath
    maxParallelForks = 1
    // Its verdict depends on the machine (the installed VLC), which no task input records: a cached or up-to-date
    // result would stand in for a run.
    doNotTrackState("Real-media tier: its verdict depends on the machine, never reuse an earlier result")
    filter {
        realMediaClasses.forEach { name: String -> includeTestsMatching(name) }
        isFailOnNoMatchingTests = true
    }
    failOnStaleClassNames(realMediaClasses)
}
