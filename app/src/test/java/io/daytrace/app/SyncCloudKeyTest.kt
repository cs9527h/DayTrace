package io.daytrace.app

import io.daytrace.app.sync.*
import org.junit.Assert.*
import org.junit.Test

class SyncCloudKeyTest {
    private val key = ByteArray(SyncCrypto.DATA_KEY_BYTES) { it.toByte() }

    @Test fun secondPhoneReadsTheSameKeyAndDifferentKeyCannotOverwriteIt() {
        val cloud = MemoryAdapter()
        SyncCloudKey.ensureUploaded(cloud, "journal", key, 1L)
        SyncCloudKey.ensureUploaded(cloud, "journal", key, 1L)
        val current = requireNotNull(SyncCloudKey.read(cloud))
        assertEquals("journal", current.spaceId)
        assertArrayEquals(key, current.dataKey)
        assertThrows(SyncException.Permanent::class.java) {
            SyncCloudKey.ensureUploaded(cloud, "journal", ByteArray(key.size), 1L)
        }
        assertThrows(SyncException.Permanent::class.java) {
            SyncCloudKey.ensureUploaded(cloud, "journal", key, 2L)
        }
        assertArrayEquals(key, requireNotNull(SyncCloudKey.read(cloud)).dataKey)
    }

    @Test fun neverMigrateALocalKeyToAnotherSpace() {
        val cloud = MemoryAdapter()
        val meta = SpaceMeta("elsewhere", 1, "none-v1", 1L)
        cloud.putIfAbsent(SyncEngine.META_KEY, SyncIndexCodec.encodeMeta(meta).toByteArray())
        assertThrows(SyncException.Permanent::class.java) {
            SyncCloudKey.ensureUploaded(cloud, "journal", key, 1L)
        }
        assertNull(cloud.get(SyncCloudKey.KEY_OBJECT))
    }

    @Test fun successfulReceiptWithoutReadableKeyFails() {
        val cloud = object : SyncAdapter by MemoryAdapter() {
            override fun putIfAbsent(key: String, bytes: ByteArray) = true
        }
        assertThrows(SyncException.Transient::class.java) {
            SyncCloudKey.ensureUploaded(cloud, "journal", key, 1L)
        }
    }
}
