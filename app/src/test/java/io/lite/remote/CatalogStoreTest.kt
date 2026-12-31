package io.lite.remote

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CatalogStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val library = DemoLibrary()
    private val key = LibraryKey(0xffffffffL, 1, 1)

    private fun info(key: LibraryKey) = obj(
        "library_version" to key.version, "track_count" to library.tracks.size,
        "folder_count" to library.folderCount, "size" to library.payload.size
    )

    private fun path(key: LibraryKey) = folder.root.resolve("${key.token}.bin")

    @Test fun onlySuccessfulPublicationPrunesOlderVersionsOfTheSameDeviceAndApi() {
        CatalogStore(folder.root).use { store ->
            fun publish(id: LibraryKey, modified: Long) {
                assertEquals(0L, store.begin(id, info(id)))
                store.append(0, library.payload)
                assertEquals(id.token, store.publish(id, info(id)).token)
                assertTrue(path(id).setLastModified(modified))
            }

            val otherDevice = key.copy(device = 7)
            val oldest = key.copy(version = 90)
            val second = key.copy(version = 6)
            val third = key.copy(version = 30)
            publish(otherDevice, 10_000)
            publish(oldest, 20_000)
            publish(second, 30_000)
            publish(third, 40_000)
            val unrelated = listOf("notes.bin", "${key.device}-1-002.bin", "${key.device}-1-2.bin",
                "${key.device}-2-1.bin", "${key.device}-1-2.bin.bak").map { name ->
                // Even a canonical name is insufficient if its header belongs to another version.
                path(oldest).copyTo(folder.root.resolve(name))
            }
            val directory = folder.newFolder("${key.device}-1-99.bin")

            store.begin(key, info(key))
            store.append(0, library.payload.clone().apply { this[0] = 0 })
            assertThrows(ProtocolError::class.java) { store.publish(key, info(key)) }
            assertFalse(path(key).exists())
            assertNotNull(store.load(oldest))
            store.discard()

            publish(key, 50_000)
            assertFalse(path(oldest).exists())
            for (id in listOf(otherDevice, second, third, key)) assertNotNull(store.load(id))
            assertTrue(unrelated.all { it.isFile })
            assertTrue(directory.isDirectory)
        }
    }

    @Test fun everyAppendRechecksOffsetAndHeaderAndDiscardClosesTheWriter() {
        CatalogStore(folder.root).use { store ->
            val partial = folder.root.resolve("download.part")
            store.begin(key, info(key))
            store.append(0, library.payload.copyOf(639))
            assertThrows(IllegalArgumentException::class.java) { store.append(0, byteArrayOf(1)) }
            partial.writeBytes(partial.readBytes().apply { this[12]++ })
            assertThrows(IllegalArgumentException::class.java) { store.append(639, byteArrayOf(1)) }
            store.discard()
            assertFalse(partial.exists())
            assertThrows(IllegalStateException::class.java) { store.append(0, byteArrayOf(1)) }
        }
    }

    @Test fun publicationChecksFinalMetadataAndClosesBeforeVerification() {
        CatalogStore(folder.root).use { store ->
            store.begin(key, info(key))
            store.append(0, library.payload)
            val changed = info(key).put("track_count", library.tracks.size + 1)
            assertThrows(IllegalArgumentException::class.java) { store.publish(key, changed) }
            assertThrows(IllegalStateException::class.java) { store.append(0, byteArrayOf(1)) }
            assertFalse(path(key).exists())
            assertEquals(library.payload.size.toLong(), store.begin(key, info(key)))
            assertEquals(key.token, store.publish(key, info(key)).token)
        }
    }
}
