@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.files

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.internal.OwnerOnlyAttributes
import java.lang.reflect.Proxy
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.WatchService
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.UserPrincipal
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Breaker round 1 of group SYNC-2 (ticket 7.0.0, plan row FI-1): the Windows principals cache of [OwnerOnlyAttributes]
 * moved from a `@Volatile` field to a `MutableStateFlow` cell. A cell drops a write whose value `equals` the current one,
 * and the cached value is a `Pair` (structural equality) while the reader matches the file system by identity (`===`).
 *
 * Contract (KDoc of the cache): "The current user and SYSTEM of one file system, resolved once and published"; a failed
 * lookup is not cached. These tests count the operating-system account lookups through the lookup-service seam: a
 * second call on the same file system must not look anything up again.
 */
class OwnerOnlyPrincipalsCacheBreakerR1Test {

    private class Principal(private val text: String) : UserPrincipal {
        override fun getName(): String = text
    }

    /** Answers every name with one shared principal per name, so two resolutions produce EQUAL lists; counts lookups. */
    private class CountingLookup : UserPrincipalLookupService() {
        private val principals: MutableMap<String, UserPrincipal> = HashMap()
        var lookups: Int = 0
            private set

        override fun lookupPrincipalByName(name: String): UserPrincipal {
            lookups++
            return principals.getOrPut(name) { Principal(name) }
        }

        override fun lookupPrincipalByGroupName(group: String): GroupPrincipal = throw UnsupportedOperationException()
    }

    /**
     * A file system whose only behaviour is its lookup service. [valueEqual] makes every instance of this class equal to
     * every other one (a provider is free to define `equals` that way; `FileSystem` does not forbid it).
     */
    private class StubFileSystem(private val lookup: UserPrincipalLookupService, private val valueEqual: Boolean) : FileSystem() {
        override fun getUserPrincipalLookupService(): UserPrincipalLookupService = lookup

        override fun equals(other: Any?): Boolean = if (valueEqual) other is StubFileSystem else this === other

        override fun hashCode(): Int = if (valueEqual) 1 else System.identityHashCode(this)

        override fun provider(): FileSystemProvider = throw UnsupportedOperationException()

        override fun close(): Unit = throw UnsupportedOperationException()

        override fun isOpen(): Boolean = true

        override fun isReadOnly(): Boolean = false

        override fun getSeparator(): String = "\\"

        override fun getRootDirectories(): Iterable<Path> = emptyList()

        override fun getFileStores(): Iterable<FileStore> = emptyList()

        override fun supportedFileAttributeViews(): Set<String> = setOf("acl")

        override fun getPath(first: String, vararg more: String): Path = throw UnsupportedOperationException()

        override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = throw UnsupportedOperationException()

        override fun newWatchService(): WatchService = throw UnsupportedOperationException()
    }

    /** A path that only knows its file system; nothing else of it is touched by the ACL branch on success. */
    private fun pathOn(fileSystem: FileSystem): Path =
        Proxy.newProxyInstance(Path::class.java.classLoader, arrayOf(Path::class.java)) { proxy, method, args ->
            when (method.name) {
                "getFileSystem" -> fileSystem
                "toString" -> "C:\\stub\\x"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Path

    private fun aclAttributes(): OwnerOnlyAttributes = object : OwnerOnlyAttributes(true, { "CORP\\jdoe" }) {
        override fun supportedViews(path: Path): Set<String> = setOf("acl")
    }

    @Test
    fun `control - a second call on the same file system looks nothing up again`() {
        val lookup: CountingLookup = CountingLookup()
        val fileSystem: StubFileSystem = StubFileSystem(lookup, valueEqual = false)
        val attributes: OwnerOnlyAttributes = aclAttributes()
        attributes.forFile(pathOn(fileSystem))
        val afterFirst: Int = lookup.lookups
        assertEquals(2, afterFirst, "control: the first call resolves the user and SYSTEM")
        attributes.forFile(pathOn(fileSystem))
        attributes.forDirectory(pathOn(fileSystem))
        assertEquals(afterFirst, lookup.lookups, "the principals of one file system are resolved once")
    }

    @Test
    fun `after a switch to another file system the new one is cached`() {
        val lookup: CountingLookup = CountingLookup()
        val first: StubFileSystem = StubFileSystem(lookup, valueEqual = false)
        val second: StubFileSystem = StubFileSystem(lookup, valueEqual = false)
        val attributes: OwnerOnlyAttributes = aclAttributes()
        attributes.forFile(pathOn(first))
        attributes.forFile(pathOn(second))
        val afterSwitch: Int = lookup.lookups
        assertEquals(4, afterSwitch, "control: the second file system is resolved on its first call")
        attributes.forFile(pathOn(second))
        assertEquals(afterSwitch, lookup.lookups, "the second file system is resolved once")
    }

    @Test
    fun `a file system equal to the cached one but not the same instance is cached after its first resolution`() {
        // The cell keeps the old Pair(first, principals) when Pair(second, equalPrincipals) is written, because the two
        // pairs are equal; the reader then never finds `second` by identity and resolves on every call.
        val lookup: CountingLookup = CountingLookup()
        val first: StubFileSystem = StubFileSystem(lookup, valueEqual = true)
        val second: StubFileSystem = StubFileSystem(lookup, valueEqual = true)
        val attributes: OwnerOnlyAttributes = aclAttributes()
        attributes.forFile(pathOn(first))
        attributes.forFile(pathOn(second))
        val afterSwitch: Int = lookup.lookups
        assertEquals(4, afterSwitch, "control: `second` is a different instance, so its first call resolves")
        repeat(3) { attributes.forFile(pathOn(second)) }
        assertEquals(
            afterSwitch,
            lookup.lookups,
            "the principals of `second` were resolved again on every call: the cache write of an equal Pair was dropped",
        )
    }
}
