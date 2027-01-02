package io.daytrace.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.daytrace.app.sync.SyncChunkedCrypto
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom

/**
 * Android 平台同步集成仪器测试（API 26 与较新版本 CI 设备执行）：
 * Keystore 包装、恢复密钥加入、错误密钥暂停、分片加密、SAF 能力声明。
 * 只用合成数据，不接真实账号与目录授权（SAF 授权需用户选择器，
 * 双实例真实目录同步仍待真机验收，见架构文档门禁）。
 * 本文件放在 androidTest/kotlin 而非 androidTest/java：后者被 test
 * 源集双跑（Robolectric），而 Robolectric 无 AndroidKeyStore，
 * Keystore 用例只能在真实设备/模拟器执行。
 */
@RunWith(AndroidJUnit4::class)
class SyncPlatformInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun keystoreWrapUnwrapRoundTripAndSpaceIsolation() {
        val spaceA = SyncSpaceKeys.newSpaceId()
        val spaceB = SyncSpaceKeys.newSpaceId()
        val dataKey = SyncCrypto.generateDataKey()
        try {
            val wrapperA = AndroidKeystoreWrapper(spaceA)
            val wrapped = wrapperA.wrap(dataKey, spaceA)
            assertFalse(wrapped.contentEquals(dataKey))
            assertArrayEquals(dataKey, wrapperA.unwrap(wrapped, spaceA))
            // 跨空间解包必须失败（别名与 AAD 双重绑定）。
            assertThrows(SyncException.Permanent::class.java) {
                AndroidKeystoreWrapper(spaceB).unwrap(wrapped, spaceB)
            }
            wrapperA.deleteKey()
            AndroidKeystoreWrapper(spaceB).deleteKey()
        } finally {
            SyncCrypto.wipe(dataKey)
        }
    }

    @Test
    fun createJoinRecoveryAndWrongKeyPause() {
        val keys = SyncSpaceKeys(context)
        val (spaceId, recovery) = keys.createSpace()
        try {
            assertTrue(keys.hasKey(spaceId))
            val loaded = keys.loadDataKey(spaceId)
            try {
                assertEquals(recovery, SyncCrypto.encodeRecoveryKey(loaded))
                assertTrue(
                    keys.verifyFingerprint(
                        spaceId, SyncCrypto.spaceFingerprint(loaded, spaceId)
                    )
                )
                assertFalse(keys.verifyFingerprint(spaceId, "00".repeat(16)))
            } finally {
                SyncCrypto.wipe(loaded)
            }
            // 错误恢复密钥立即拒绝，不落盘覆盖。
            assertThrows(SyncException.Permanent::class.java) {
                keys.joinWithRecoveryKey(spaceId, "AAAA-AAAA-AAAA")
            }
            // 新设备模拟：删本机密钥后用恢复密钥重新加入。
            keys.forgetSpace(spaceId)
            assertFalse(keys.hasKey(spaceId))
            assertThrows(SyncException.Permanent::class.java) { keys.loadDataKey(spaceId) }
            keys.joinWithRecoveryKey(spaceId, recovery)
            val rejoined = keys.loadDataKey(spaceId)
            try {
                assertEquals(recovery, SyncCrypto.encodeRecoveryKey(rejoined))
            } finally {
                SyncCrypto.wipe(rejoined)
            }
        } finally {
            keys.forgetSpace(spaceId)
        }
    }

    @Test
    fun chunkedEncryptionOnDevice() {
        val dataKey = SyncCrypto.generateDataKey()
        try {
            val plain = ByteArray(2 * 1024 * 1024 + 3).also { SecureRandom().nextBytes(it) }
            val container = SyncChunkedCrypto.encrypt(dataKey, plain, "blobs/device")
            assertArrayEquals(
                plain, SyncChunkedCrypto.decrypt(dataKey, container, "blobs/device")
            )
        } finally {
            SyncCrypto.wipe(dataKey)
        }
    }

    @Test
    fun safCapabilitiesAreHonestlyDegraded() {
        // 无授权时 hasPersistable 为 false；能力声明不得宣称多写安全。
        assertFalse(SafSyncAdapter.hasPersistable(context, null))
        val adapter = SafSyncAdapter(
            context,
            android.net.Uri.parse("content://com.example.documents/tree/root")
        )
        assertFalse(adapter.capabilities.supportsMultiDeviceWrite())
        assertFalse(adapter.capabilities.conditionalWrite)
        assertFalse(adapter.capabilities.atomicWrite)
    }

    @Test
    fun schedulerDoesNothingWhenDisabled() {
        val config = SyncExperimentConfig(context)
        val wasEnabled = config.enabled
        try {
            config.enabled = false
            // 未启用时调度入口直接返回，不抛错、不启动任务。
            SyncScheduler.enqueueManual(context)
            SyncScheduler.enqueueAfterSave(context)
            SyncScheduler.updatePeriodic(context)
            SyncScheduler.cancelAll(context)
        } finally {
            config.enabled = wasEnabled
        }
    }
}
