@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/** FFM is final in JDK 22. */
internal const val FFM_MINIMUM_RUNTIME: Int = 22

/** The class the `ffm` compilation provides; loaded by name so a JDK 21 process never links it. */
internal const val NATIVE_HOSTS_CLASS: String = "io.github.jamal_wia.kmptoolkit.core.audio.ffm.NativeAudioHosts"

/** What the gate reads from the process: injectable, so every branch is testable on any machine. */
internal class HostEnvironment(
    val osName: String,
    val runtimeFeature: Int,
    val loadClass: (String) -> Class<*>,
) {
    internal companion object {
        fun system(): HostEnvironment = HostEnvironment(
            osName = System.getProperty("os.name").orEmpty(),
            runtimeFeature = Runtime.version().feature(),
            loadClass = { Class.forName(it, true, HostEnvironment::class.java.classLoader) },
        )
    }
}

/**
 * The host to use when the native one is preferred: the native one when the runtime has FFM and the provider gives one,
 * otherwise [javaSound] (carrying the load failure, if loading failed).
 */
internal fun selectNativeHost(environment: HostEnvironment, javaSound: () -> DesktopAudioHost): DesktopAudioHost {
    if (environment.runtimeFeature < FFM_MINIMUM_RUNTIME) return javaSound()
    val failure: Throwable = try {
        val provider: NativeAudioHostProvider = environment.loadClass(NATIVE_HOSTS_CLASS)
            .getDeclaredConstructor()
            .newInstance() as NativeAudioHostProvider
        return provider.create(environment.osName) ?: javaSound()
    } catch (error: Exception) {
        error
    } catch (error: LinkageError) {
        error
    }
    return FallbackHost(javaSound(), failure)
}

/**
 * The host [select] gives, kept for the process once it came without a failure. A native host that could not be had is
 * asked for again at the next call: a sound server may not have been up yet, as for an application started at login.
 */
internal class NativeChoice(private val select: () -> DesktopAudioHost) {
    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by [lock].
    private var kept: DesktopAudioHost? = null

    fun get(): DesktopAudioHost = lock.exclusive {
        kept ?: select().also { if (it.nativeFailure == null) kept = it }
    }
}

private class FallbackHost(
    private val delegate: DesktopAudioHost,
    override val nativeFailure: Throwable,
) : DesktopAudioHost by delegate
