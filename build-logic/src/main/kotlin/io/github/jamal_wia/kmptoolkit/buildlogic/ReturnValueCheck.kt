package io.github.jamal_wia.kmptoolkit.buildlogic

import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode

/**
 * Turns the compiler's unused return value check (on by default since Kotlin 2.5.0) off for test compilations: a test
 * calls a function for its effect and asserts on the state it leaves, or expects it to throw, so an unused result is
 * the normal case there. Production source sets keep the default, where an ignored result is written as `val _ = ...`.
 */
@OptIn(ExperimentalKotlinGradlePluginApi::class)
internal fun ignoreUnusedResultsInTests(kotlin: KotlinMultiplatformExtension) {
    kotlin.returnValueCheckerModeForTests.set(ReturnValueCheckerMode.Disabled)
}
