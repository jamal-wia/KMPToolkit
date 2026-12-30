package io.github.jamal_wia.kmptoolkit.storage

import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.CrossProcessLock
import java.io.File
import java.nio.file.Files
import io.github.jamal_wia.kmptoolkit.testsupport.TestFs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Plan S7 and 6.1 T10 on a POSIX host, for the plain desktop store: its data file, its lock file and a directory the store
 * creates are owner-only; an existing directory is never changed; an external `chmod` of the data file is undone by the next
 * write. The Windows ACL half and the file-system mechanics are `kmptoolkit-files`' own tests.
 */
class JvmKeyValueStorageOwnerOnlyTest {

    private val root: File = Files.createTempDirectory("kmptoolkit-owneronly").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `the data file, the lock file and a directory the store creates are owner-only`() = runBlocking {
        val created = File(root, "created")
        val storage: KeyValueStorage = createKeyValueStorage(created, StorageConfig("x"))

        assertEquals(StorageResult.Success(Unit), storage.put("k", "v"))

        val data = File(created, "${plainStoreId("x")}.properties")
        assertTrue(TestFs.isOwnerOnly(data), "the data file")
        assertTrue(TestFs.isOwnerOnly(File(created, CrossProcessLock.lockNameOf(data.name))), "the lock file")
        assertTrue(TestFs.isOwnerOnly(created), "a directory the store created")
    }

    @Test
    fun `an existing directory keeps its access and an outsider widening the data file is undone by the next write`() = runBlocking {
        val existing = File(root, "existing").also { it.mkdirs() }
        TestFs.widenAccess(existing)
        val storage: KeyValueStorage = createKeyValueStorage(existing, StorageConfig("x"))
        assertEquals(StorageResult.Success(Unit), storage.put("k", "v"))
        val data = File(existing, "${plainStoreId("x")}.properties")
        assertFalse(TestFs.isOwnerOnly(existing), "an existing directory is never tightened")

        TestFs.widenAccess(data)
        assertFalse(TestFs.isOwnerOnly(data), "control: the outsider's change took effect")
        assertEquals(StorageResult.Success(Unit), storage.put("k", "v2"))

        assertTrue(TestFs.isOwnerOnly(data), "the next write replaced the file with an owner-only one")
    }
}
