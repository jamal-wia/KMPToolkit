@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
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
    fun theShippedNativeClassLoadsAndHasNoBindingYet() {
        val provider: NativeAudioHostProvider = Class.forName(NATIVE_HOSTS_CLASS)
            .getDeclaredConstructor()
            .apply { isAccessible = true }
            .newInstance() as NativeAudioHostProvider

        for (os: String in listOf("Mac OS X", "Windows 11", "Linux", "Plan9")) assertNull(provider.create(os), os)
    }

    @Test
    fun theSameHostIsReturnedForTheSameChoice() {
        assertSame(desktopAudioHost(preferNative = false), desktopAudioHost(preferNative = false))
        assertSame(desktopAudioHost(preferNative = true), desktopAudioHost(preferNative = true))
        assertTrue(desktopAudioHost(preferNative = true).runtime == DesktopAudioRuntime.JAVA_SOUND_ONLY)
    }
}
