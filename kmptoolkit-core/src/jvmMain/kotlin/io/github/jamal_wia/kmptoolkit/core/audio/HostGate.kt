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

/** How long a failed look for a sound server is believed. */
private const val RETRY_NANOS: Long = 10_000_000_000L

/**
 * The host [select] gives, kept for the process. Only a native host that found no sound server, which may not have been
 * up yet (an application started at login), is asked for again: at a later call, at most once in ten seconds, by one
 * caller while the others are answered with what there is. A missing library or a load error does not change.
 */
internal class NativeChoice(
    private val nanoTime: () -> Long = System::nanoTime,
    private val select: () -> DesktopAudioHost,
) {
    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by [lock].
    private var last: DesktopAudioHost? = null
    private var askedAt: Long = 0L
    private var retrying: Boolean = false

    fun get(): DesktopAudioHost {
        var retry = false
        val current: DesktopAudioHost = lock.exclusive {
            val had: DesktopAudioHost? = last
            // The first look is waited for by everybody: capture and playback must share one host.
            if (had == null) return@exclusive select().also { keep(it) }
            retry = !retrying && had.nativeFailure is DesktopAudioException && nanoTime() - askedAt >= RETRY_NANOS
            if (retry) retrying = true
            had
        }
        if (!retry) return current
        var fresh: DesktopAudioHost = current
        try {
            fresh = select()
        } finally {
            lock.exclusive {
                retrying = false
                keep(fresh)
            }
        }
        return fresh
    }

    private fun keep(host: DesktopAudioHost) {
        last = host
        askedAt = nanoTime()
    }
}

private class FallbackHost(
    private val delegate: DesktopAudioHost,
    override val nativeFailure: Throwable,
) : DesktopAudioHost by delegate
