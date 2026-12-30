package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

import java.io.File
import kotlin.test.Test
import org.junit.Assume.assumeTrue

/** The real bindings, as far as they can be exercised without a sound server: they skip off Linux and without the library. */
class LinuxSystemTest {

    @Test
    fun everySymbolTheBindingsUseIsThere() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux"))
        assumeTrue(
            listOf("/usr/lib", "/usr/lib64", "/usr/lib/x86_64-linux-gnu", "/usr/lib/aarch64-linux-gnu")
                .any { File(it, "libpulse.so.0").exists() },
        )
        PulseLibrary()
    }
}
