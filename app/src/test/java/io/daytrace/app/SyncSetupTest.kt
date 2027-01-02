package io.daytrace.app

import io.daytrace.app.sync.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SyncSetupTest {
    @Test fun blankJoinNeverOpensOldSpaceAndRetriesReportsInPlace() = runBlocking {
        val prepared = mutableListOf<Boolean>()
        var attempts = 0
        val result = firstPlainSync(false, { prepared += it }, { merge ->
            assertFalse(merge)
            if (++attempts == 1) SyncReport(failures = 1, problem = SyncProblem.from(
                SyncException.Permanent("OneDrive PUT(create) HTTP 404")))
            else SyncReport(pushed = 2)
        }, {})
        assertEquals(listOf(true), prepared)
        assertEquals(2, attempts)
        assertEquals(2, result.pushed)
    }

    @Test fun missingRemoteBodyProducesTypedReportAndOneNewSpace() = runBlocking {
        val old = MemoryAdapter()
        val source = SyncReplica.inMemory("source")
        source.upsertEntry("item", EntryPayload(text = "合成", epochMilli = 123, zoneId = "UTC"))
        assertTrue(SyncEngine(source).sync(old).succeeded)
        val change = old.list("changes/").single()
        assertTrue(old.delete(change.key))
        val target = SyncReplica.inMemory("target")
        val attempts = mutableListOf<Boolean>()
        val clean = MemoryAdapter()
        val result = firstPlainSync(true, { attempts += it }, { merge ->
            if (merge) SyncEngine(target).pull(old).also {
                assertFalse(it.succeeded)
                assertTrue(it.problem!!.incompleteRemote)
            } else {
                val local = SyncReplica.inMemory("local")
                local.upsertEntry("own", EntryPayload(text = "本机合成", epochMilli = 456, zoneId = "UTC"))
                SyncEngine(local).sync(clean)
            }
        }, {})
        assertTrue(result.succeeded)
        assertEquals(listOf(false, true), attempts)
        assertNull(old.get(change.key))
        assertEquals(1, clean.list("changes/").size)
        assertEquals("none-v1", SyncPlaintext.remoteMeta(clean)!!.encryptionConfig)
    }

    @Test fun missingMetadataFallsBackButForbiddenAndLocalFailuresDoNot() = runBlocking {
        val prepared = mutableListOf<Boolean>()
        firstPlainSync(true, {
            prepared += it
            if (!it) throw IncompleteSpace()
        }, { SyncReport() })
        assertEquals(listOf(false, true), prepared)
        for (error in listOf(SyncException.Permanent("S3 GET HTTP 403"),
            SyncException.Integrity("本地附件损坏"), SyncException.Transient("连接中断"))) {
            val spaces = mutableListOf<Boolean>()
            val failed = firstPlainSync(true, { spaces += it }, {
                SyncReport(failures = 1, problem = SyncProblem.from(error))
            })
            assertFalse(failed.succeeded)
            assertEquals(listOf(false), spaces)
        }
    }

    @Test fun onlyCompletedSpacesAreDiscoverableAndExistingMarkersAreNotOverwritten() {
        val directory = MemoryAdapter()
        val id = "space-" + java.util.UUID.randomUUID()
        val params = SyncChannelParams()
        assertNull(SyncSpaceDirectory.newest(directory))
        for (channel in syncWizardChannels) {
            assertFalse(SyncSpaceDirectory.matches(params, channel, id))
            val joined = params.atFolder(channel, SyncSpaceDirectory.folder(id))
            assertTrue(SyncSpaceDirectory.matches(joined, channel, id))
        }
        SyncSpaceDirectory.publish(directory, id)
        SyncSpaceDirectory.publish(directory, id)
        assertEquals(id, SyncSpaceDirectory.newest(directory))
        assertTrue(directory.delete(id))
        assertTrue(directory.putIfAbsent(id, "other".toByteArray()))
        assertThrows(SyncException.Integrity::class.java) { SyncSpaceDirectory.publish(directory, id) }
        assertThrows(SyncException.Integrity::class.java) { SyncSpaceDirectory.newest(directory) }
        assertEquals("other", directory.get(id)!!.bytes.decodeToString())
    }

    @Test fun diagnosticOnlyContainsProtocolLabels() {
        val reason = SyncException.Permanent("阶段:new-upload OneDrive PUT(create) HTTP 404 https://invalid/private?token=secret")
        val label = syncProblemText(reason, SyncChannel.ONEDRIVE)
        assertTrue(label.contains("new-upload"))
        assertTrue(label.contains("OneDrive PUT(create)"))
        assertTrue(label.contains("HTTP 404"))
        assertFalse(label.contains("secret"))
    }
}
