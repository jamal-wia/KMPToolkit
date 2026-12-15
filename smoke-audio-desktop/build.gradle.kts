import java.time.Duration

plugins {
    kotlin("jvm")
    // This host applies no library convention plugin, so it asks for the sync-hygiene scan by id (D-8): it scans src/main and src/test.
    id("kmptoolkit.synchygiene")
    id("kmptoolkit.testguard") // replaces a test worker after 200 classes and ends one that runs out of memory
}

// Not published, never in the BOM (the BOM lists only projects named kmptoolkit-*; `kmptoolkit.publish` is not applied), and
// not a library: the JVM publication smoke of the desktop audio player (audio plan 5.9) and recorder.
//
//   ./gradlew :smoke-audio-desktop:smokeAudioDesktop                          project dependencies (default)
//   ./gradlew :smoke-audio-desktop:smokeAudioDesktop -PusePublishedArtifacts  the released artifacts by coordinate, through the BOM
//   -Pkmptoolkit.smoke.required=true                                          a skipped engine becomes a failure
//
// The task runs `main` on a JDK 25 launcher (OpenJFX 27 cannot load on an older JDK) and prints the verdict: SMOKE-RESULT: PASS,
// PASS-WITH-SKIP (<engines>) or FAIL. The smoke checks that the artifacts resolve and run, nothing more.

// Same switch as sample/build.gradle.kts: after a release, resolving by coordinate is the only way to catch a broken POM, a missing
// variant, or a publication that omits a target. The default keeps `./gradlew build` working on a fresh clone with nothing published.
val usePublishedArtifacts: Boolean = providers.gradleProperty("usePublishedArtifacts").isPresent

/**
 * OpenJFX publishes its classes only in OS-specific jars, and neither audio engine artifact depends on them (the app supplies the
 * runtime for each OS it ships to), so this host adds the jars of the machine it runs on. Same selection as the engine builds.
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
    jvmToolchain(25)
}

dependencies {
    if (usePublishedArtifacts) {
        implementation(platform("io.github.jamal-wia:kmptoolkit-bom:${providers.gradleProperty("kmptoolkit.version").get()}"))
        implementation("io.github.jamal-wia:kmptoolkit-audio-player")
        implementation("io.github.jamal-wia:kmptoolkit-audio-player-javafx")
        implementation("io.github.jamal-wia:kmptoolkit-audio-player-vlcj")
        implementation("io.github.jamal-wia:kmptoolkit-audio-recorder")
        implementation("io.github.jamal-wia:kmptoolkit-audio-recorder-opus")
    } else {
        implementation(project(":kmptoolkit-audio-player"))
        implementation(project(":kmptoolkit-audio-player-javafx"))
        implementation(project(":kmptoolkit-audio-player-vlcj"))
        implementation(project(":kmptoolkit-audio-recorder"))
        implementation(project(":kmptoolkit-audio-recorder-opus"))
    }
    implementation(libs.kotlinx.coroutines.core)
    runtimeOnly(openJfx(libs.openjfx.base)) { isTransitive = false }
    runtimeOnly(openJfx(libs.openjfx.graphics)) { isTransitive = false }
    runtimeOnly(openJfx(libs.openjfx.media)) { isTransitive = false }
    testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach { useJUnit() }

val required: Boolean = providers.gradleProperty("kmptoolkit.smoke.required").orNull == "true"

tasks.register<JavaExec>("smokeAudioDesktop") {
    group = "verification"
    description = "Runs the desktop audio publication smoke (project dependencies, or -PusePublishedArtifacts by coordinate)."
    // The verdict rules are checked first, so a wrong rule fails the gate before it can judge a run.
    dependsOn("test")
    classpath = sourceSets.getByName("main").runtimeClasspath
    mainClass.set("io.github.jamal_wia.kmptoolkit.smoke.audio.MainKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty("kmptoolkit.smoke.required", required.toString())
    // A hang of a library call must fail the gate, not block it: the smoke bounds its own steps, this is the backstop.
    timeout.set(Duration.ofMinutes(3))
    // The verdict of an earlier run must never stand in for this one.
    outputs.upToDateWhen { false }
}
