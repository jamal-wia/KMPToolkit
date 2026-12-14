@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job

private val idleHost: DesktopAudioHost = JavaSoundHost(FakeLineCatalog(), CoroutineScope(Job().apply { cancel() }))
private val nativeHost: DesktopAudioHost = JavaSoundHost(FakeLineCatalog(), CoroutineScope(Job().apply { cancel() }))

class ProvidingHosts : NativeAudioHostProvider {
    override fun create(osName: String): DesktopAudioHost? = nativeHost.takeIf { osName == "SomeOS" }
}

class HostGateTest {

    private val requested: MutableList<String> = mutableListOf()

    private fun select(feature: Int, osName: String = "SomeOS", load: (String) -> Class<*>): DesktopAudioHost =
        selectNativeHost(HostEnvironment(osName, feature) { requested.add(it); load(it) }) { idleHost }

    @Test
    fun belowJdk22JavaSoundServesAndNoNativeClassIsAskedFor() {
        val host: DesktopAudioHost = select(21) { error("must not load") }

        assertSame(idleHost, host)
        assertEquals(emptyList(), requested)
        assertEquals(DesktopAudioRuntime.JAVA_SOUND_ONLY, host.runtime)
        assertNull(host.nativeFailure)
    }

    @Test
    fun fromJdk22TheNativeClassIsAskedForByItsExactName() {
        val host: DesktopAudioHost = select(22) { ProvidingHosts::class.java }

        assertEquals(listOf("io.github.jamal_wia.kmptoolkit.core.audio.ffm.NativeAudioHosts"), requested)
        assertSame(nativeHost, host)
    }

    @Test
    fun anOperatingSystemWithoutANativeHostFallsBackWithoutAFailure() {
        val host: DesktopAudioHost = select(22, osName = "Plan9") { ProvidingHosts::class.java }

        assertSame(idleHost, host)
        assertNull(host.nativeFailure)
    }

    @Test
    fun aNativeHostThatCannotLoadFallsBackAndKeepsTheReason() {
        val missing = ClassNotFoundException("gone")
        val broken = NoClassDefFoundError("broken")

        val absent: DesktopAudioHost = select(22) { throw missing }
        val linkage: DesktopAudioHost = select(25) { throw broken }

        assertEquals(DesktopAudioRuntime.JAVA_SOUND_ONLY, absent.runtime)
        assertSame(missing, absent.nativeFailure)
        assertSame(broken, linkage.nativeFailure)
    }

    @Test
    fun theShippedNativeClassLoadsAndASystemWithoutABindingGetsNone() {
        val provider: NativeAudioHostProvider = Class.forName(NATIVE_HOSTS_CLASS)
            .getDeclaredConstructor()
            .apply { isAccessible = true }
            .newInstance() as NativeAudioHostProvider

        for (os: String in listOf("Plan9")) assertNull(provider.create(os), os)
    }

    @Test
    fun aHostThatFoundNoSoundServerIsAskedForAgainAfterTenSecondsAndKeptOnceHad() {
        var now = 0L
        var server = false
        var selections = 0
        val choice = NativeChoice({ now }) {
            selections++
            select(22) {
                if (server) ProvidingHosts::class.java else throw DesktopAudioException(DesktopAudioError.FAILED)
            }
        }

        assertEquals(DesktopAudioRuntime.JAVA_SOUND_ONLY, choice.get().runtime)
        server = true
        now += 9_999_999_999L
        assertEquals(DesktopAudioRuntime.JAVA_SOUND_ONLY, choice.get().runtime)
        assertEquals(1, selections)
        now += 1L
        assertSame(nativeHost, choice.get())
        now += 60_000_000_000L
        assertSame(nativeHost, choice.get())
        assertEquals(2, selections)
    }

    @Test
    fun aNativeHostThatCannotLoadIsNotAskedForAgain() {
        var now = 0L
        var selections = 0
        val choice = NativeChoice({ now }) {
            selections++
            select(22) { throw ClassNotFoundException("gone") }
        }

        val first: DesktopAudioHost = choice.get()
        now += 60_000_000_000L

        assertSame(first, choice.get())
        assertEquals(1, selections)
    }

    @Test
    fun theSameHostIsReturnedForTheSameChoice() {
        assertSame(desktopAudioHost(preferNative = false), desktopAudioHost(preferNative = false))
        assertSame(desktopAudioHost(preferNative = true), desktopAudioHost(preferNative = true))
    }
}
