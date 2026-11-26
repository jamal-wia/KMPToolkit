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
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.UserPrincipal
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Breaker round 2 of group SYNC-2 (ticket 7.0.0, plan row FI-1, attacking the round-1 fix `Resolved` holder): several
 * threads race the single-entry principals cache with DIFFERENT file systems, all value-equal to each other. Whatever
 * interleaving happens, each call must answer the principals of ITS OWN file system (never a neighbour's published
 * entry), and once the storm is over a repeated call on the last published file system must not look anything up.
 * The assertions hold under every interleaving, so the test is deterministic; there is no randomness.
 */
class OwnerOnlyPrincipalsCacheBreakerR2Test {

    private class Principal(private val text: String) : UserPrincipal {
        override fun getName(): String = text
    }

    /** Answers `<tag>:<name>`, so a principal says which file system resolved it; counts lookups. */
    private class TaggedLookup(private val tag: String, private val lookups: MutableStateFlow<Int>) : UserPrincipalLookupService() {
        override fun lookupPrincipalByName(name: String): UserPrincipal {
            lookups.update { it + 1 }
            return Principal("$tag:$name")
        }

        override fun lookupPrincipalByGroupName(group: String): GroupPrincipal = throw UnsupportedOperationException()
    }

    /** Every instance equals every other one (value equality the provider is free to define). */
    private class EqualFileSystem(private val lookup: UserPrincipalLookupService) : FileSystem() {
        override fun getUserPrincipalLookupService(): UserPrincipalLookupService = lookup

        override fun equals(other: Any?): Boolean = other is EqualFileSystem

        override fun hashCode(): Int = 1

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

    @Suppress("UNCHECKED_CAST")
    private fun principalNames(attributes: OwnerOnlyAttributes, fileSystem: FileSystem): List<String> =
        (attributes.forFile(pathOn(fileSystem)).single().value() as List<AclEntry>).map { it.principal().name }

    @Test
    fun `racing threads on value-equal file systems each get their own principals`() {
        val attributes: OwnerOnlyAttributes = object : OwnerOnlyAttributes(true, { "CORP\\jdoe" }) {
            override fun supportedViews(path: Path): Set<String> = setOf("acl")
        }
        val threads: Int = 8
        val rounds: Int = 200
        val counters: List<MutableStateFlow<Int>> = List(threads) { MutableStateFlow(0) }
        val systems: List<EqualFileSystem> = List(threads) { index -> EqualFileSystem(TaggedLookup("fs$index", counters[index])) }
        val wrong: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        val workers: List<Thread> = List(threads) { index ->
            thread {
                repeat(rounds) { round: Int ->
                    val names: List<String> = principalNames(attributes, systems[index])
                    if (names.any { !it.startsWith("fs$index:") }) wrong.update { it + "thread $index round $round got $names" }
                }
            }
        }
        workers.forEach { it.join(30_000) }
        assertFalse(workers.any { it.isAlive }, "every worker finished")
        assertEquals(emptyList(), wrong.value, "a call answered another file system's principals")

        // Quiescent: the last file system asked alone is resolved once, then cached.
        val last: EqualFileSystem = systems[0]
        principalNames(attributes, last)
        val settled: Int = counters[0].value
        repeat(5) { assertTrue(principalNames(attributes, last).all { it.startsWith("fs0:") }) }
        assertEquals(settled, counters[0].value, "after the storm the cache hits for the file system published last")
    }
}
