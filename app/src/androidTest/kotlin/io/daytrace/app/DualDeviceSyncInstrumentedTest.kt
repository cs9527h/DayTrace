package io.daytrace.app

import androidx.test.platform.app.InstrumentationRegistry
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.ServerSyncAdapter
import io.daytrace.app.sync.StampPayload
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncReplica
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

/**
 * 双 Android 实例联网同步验收（第七阶段，CI sync-real-services.yml）。
 *
 * 三阶段各在全新模拟器安装上运行，本地状态不跨阶段保留，收敛只能靠
 * 自建服务端：push（API 26 建空间写合成日记）→ pull-edit（API 36
 * 拉取断言并编辑新增）→ verify（API 26 拉取断言收敛）。
 * 无 instrumentation 参数时直接失败（不 Assume 跳过冒充通过）；
 * 本类位于 androidTest/kotlin 设备专用目录，不进 Robolectric 双跑。
 * 数据密钥由固定合成种子派生，仅 CI 一次性账号/空间使用。
 */
class DualDeviceSyncInstrumentedTest {

    private fun arg(name: String): String =
        InstrumentationRegistry.getArguments().getString(name)
            ?.takeIf { it.isNotBlank() }
            ?: fail("缺少 instrumentation 参数 $name（双实例 CI 专用）").let { "" }

    @Test
    fun dualDevicePhase() {
        val phase = arg("daytrace.phase")
        val serverUrl = arg("daytrace.serverUrl")
        val username = arg("daytrace.username")
        val password = arg("daytrace.password")
        val login = ServerSyncAdapter.login(
            serverUrl, username, password, "dual-$phase",
            allowInsecureHttp = true
        )
        val space = ServerSyncAdapter.listSpaces(
            serverUrl, login.token, allowInsecureHttp = true
        ).firstOrNull { it.name == SPACE_NAME }
            ?: ServerSyncAdapter.createSpace(
                serverUrl, login.token, SPACE_NAME, allowInsecureHttp = true
            )
        val adapter = ServerSyncAdapter(
            serverUrl, login.token, space.spaceId,
            deviceId = login.deviceId, allowInsecureHttp = true
        )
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

    private companion object {
        const val SPACE_NAME = "dual-ci"
    }
}
