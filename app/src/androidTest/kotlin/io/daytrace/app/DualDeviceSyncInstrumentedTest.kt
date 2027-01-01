package io.daytrace.app

import androidx.test.platform.app.InstrumentationRegistry
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.S3SyncAdapter
import io.daytrace.app.sync.S3Config
import io.daytrace.app.sync.StampPayload
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncReplica
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

/** 三次独立内存副本，只通过真实 S3 桶传递合成数据。 */
class DualDeviceSyncInstrumentedTest {

    private fun arg(name: String): String =
        InstrumentationRegistry.getArguments().getString(name)
            ?.takeIf { it.isNotBlank() }
            ?: fail("缺少 instrumentation 参数 $name（双实例 CI 专用）").let { "" }

    @Test
    fun dualDevicePhase() {
        val phase = arg("daytrace.phase")
        val fixture = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "handoff")
        val credentials = fixture.readLines()
        check(fixture.delete())
        val adapter = S3SyncAdapter(S3Config("http://127.0.0.1:18787", "us-east-1", "daytrace-ci",
            accessKeyId = credentials[0], secretAccessKey = credentials[1], prefix = "dual",
            pathStyle = true, allowInsecureLocalhost = true))
        SyncChannels.requireWritable(SyncChannels.probe(SyncChannel.S3, adapter))
        val dataKey = MessageDigest.getInstance("SHA-256")
            .digest("daytrace-dual-ci-synthetic".toByteArray())
        val replica = SyncReplica.inMemory("dual-$phase")
        val engine = SyncEngine(replica, dataKey = dataKey)
        fun text(id: String) =
            (replica.record(id)?.payload as? EntryPayload)?.text
        when (phase) {
            "push" -> {
                replica.upsertEntry("dual-entry-1", entry("合成日记一"))
                replica.upsertEntry("dual-entry-2", entry("合成日记二"))
                replica.localUpsert(
                    "2027-01-01", io.daytrace.app.sync.EntityKind.STAMP,
                    StampPayload("2027-01-01", "study")
                )
                val report = engine.sync(adapter)
                assertEquals("sync errors: ${report.errors}", 0, report.failures)
                assertTrue(replica.pendingChanges().isEmpty())
            }
            "pull-edit" -> {
                var report = engine.sync(adapter)
                assertEquals("sync errors: ${report.errors}", 0, report.failures)
                assertEquals("合成日记一", text("dual-entry-1"))
                assertEquals("合成日记二", text("dual-entry-2"))
                replica.upsertEntry("dual-entry-1", entry("合成日记一·B编辑"))
                replica.upsertEntry("dual-entry-3", entry("合成日记三·B新增"))
                report = engine.sync(adapter)
                assertEquals("sync errors: ${report.errors}", 0, report.failures)
            }
            "verify" -> {
                val report = engine.sync(adapter)
                assertEquals("sync errors: ${report.errors}", 0, report.failures)
                assertEquals("合成日记一·B编辑", text("dual-entry-1"))
                assertEquals("合成日记二", text("dual-entry-2"))
                assertEquals("合成日记三·B新增", text("dual-entry-3"))
                assertEquals(
                    "study",
                    (replica.record("2027-01-01")?.payload as? StampPayload)
                        ?.stampId
                )
            }
            else -> fail("未知 phase: $phase")
        }
    }

    private fun entry(text: String) = EntryPayload(
        text = text, epochMilli = 1_798_761_600_000L, zoneId = "Asia/Shanghai"
    )

}
