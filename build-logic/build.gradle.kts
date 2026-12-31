import org.gradle.process.CommandLineArgumentProvider

plugins {
    `kotlin-dsl`
}

group = "io.github.jamal_wia.kmptoolkit.buildlogic"

dependencies {
    // compileOnly, not implementation: these plugins are applied to the *consuming* project, which
    // brings its own copy via the root build's classpath. Leaking them as `implementation` would
    // put two copies of AGP/KGP on the same classpath and fail with a duplicate-class error.
    compileOnly(libs.android.gradlePlugin)
    compileOnly(libs.kotlin.gradlePlugin)
    compileOnly(libs.compose.gradlePlugin)
    compileOnly(libs.composeCompiler.gradlePlugin)
    compileOnly(libs.mavenPublish.gradlePlugin)

    // Unit tests of the path-hygiene scanner; run by the root `checkBuildLogic` task.
    testImplementation(kotlin("test"))
    // Gradle TestKit is part of Gradle itself, not a library: it runs the real test-worker guard on small fixture builds.
    testImplementation(gradleTestKit())
    // The wiring of `kmptoolkit.swiftshim` is checked on a real Kotlin Multiplatform project.
    testImplementation(libs.kotlin.gradlePlugin)
}

// Annotations only, and not in the artifacts the main build resolves: keep an offline machine able to run the tests.
configurations.testRuntimeClasspath {
    exclude(group = "com.google.errorprone", module = "error_prone_annotations")
}

tasks.test {
    useJUnit()
    // TestKit's own Gradle user home and project cache for the fixture builds of the test-worker guard tests: the compiled
    // fixture scripts are reused between the runs of one test class. Passed as a JVM argument that is not a task input, because
    // an absolute path as a system property would be part of the cache key and the same sources in another checkout would miss.
    jvmArgumentProviders += CommandLineArgumentProvider {
        listOf("-Dkmptoolkit.testKitDir=" + layout.buildDirectory.dir("testkit").get().asFile.absolutePath)
    }
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Plugin ids are `kmptoolkit.<capability>`, so a module's plugins block states what the module
// *is* (a published library, a Compose UI module, an Android-tested module) instead of restating
// target lists, SDK levels, and a ~150-line publishing block per module.
gradlePlugin {
    plugins {
        register("library") {
            id = "kmptoolkit.library"
            implementationClass = "io.github.jamal_wia.kmptoolkit.buildlogic.LibraryConventionPlugin"
        }
        register("libraryJvm") {
            id = "kmptoolkit.library.jvm"
            implementationClass = "io.github.jamal_wia.kmptoolkit.buildlogic.JvmLibraryConventionPlugin"
        }
        register("compose") {
            id = "kmptoolkit.compose"
            implementationClass = "io.github.jamal_wia.kmptoolkit.buildlogic.ComposeConventionPlugin"
        }
        register("composeSdk") {
            id = "kmptoolkit.composesdk"
            implementationClass = "io.github.jamal_wia.kmptoolkit.buildlogic.ComposeSdkConventionPlugin"
        }
        register("publish") {
            id = "kmptoolkit.publish"
            implementationClass = "io.github.jamal_wia.kmptoolkit.buildlogic.PublishConventionPlugin"
        }
        register("swiftshim") {
            id = "kmptoolkit.swiftshim"
            implementationClass = "io.github.jamal_wia.kmptoolkit.buildlogic.SwiftShimConventionPlugin"
        }
        register("ffm") {
            id = "kmptoolkit.ffm"
            implementationClass = "io.github.jamal_wia.kmptoolkit.buildlogic.FfmConventionPlugin"
        }
        register("synchygiene") {
            id = "kmptoolkit.synchygiene"
            implementationClass = "io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneConventionPlugin"
        }
        register("testguard") {
            id = "kmptoolkit.testguard"
            implementationClass = "io.github.jamal_wia.kmptoolkit.buildlogic.TestWorkerGuardConventionPlugin"
        }
        register("androidtest") {
            id = "kmptoolkit.androidtest"
            implementationClass = "io.github.jamal_wia.kmptoolkit.buildlogic.AndroidTestConventionPlugin"
        }
    }
}
