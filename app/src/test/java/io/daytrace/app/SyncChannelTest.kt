package io.daytrace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import io.daytrace.app.sync.Capabilities
import io.daytrace.app.sync.SyncException
import org.junit.Assert.assertThrows
import org.junit.Test

/** 渠道凭据编解码与单写者确认指纹（纯逻辑，不触 Keystore）。 */
class SyncChannelTest {

    @Test
    fun credentialMapRoundTripsSpecialCharacters() {
        val values = mapOf(
            SyncCredentialKeys.S3_SECRET to "a+b/c=\n秘密\t",
            SyncCredentialKeys.SERVER_TOKEN to "token-123"
        )
        assertEquals(values, decodeCredentialMap(encodeCredentialMap(values)))
        assertEquals(emptyMap<String, String>(), decodeCredentialMap(ByteArray(0)))
    }

    @Test
    fun fingerprintChangesWithLocationNotSecrets() {
        val base = SyncChannelParams(
            s3Endpoint = "https://s3.example.com",
            s3Bucket = "bucket-a",
            s3Prefix = "daytrace/v1"
        )
        val same = base.copy()
        val moved = base.copy(s3Bucket = "bucket-b")
        assertEquals(
            base.fingerprint(SyncChannel.S3, "space-1", null),
            same.fingerprint(SyncChannel.S3, "space-1", null)
        )
        assertNotEquals(
            base.fingerprint(SyncChannel.S3, "space-1", null),
            moved.fingerprint(SyncChannel.S3, "space-1", null)
        )
        // 指纹不含端点明文。
        assertEquals(
            false,
            base.fingerprint(SyncChannel.S3, "space-1", null)
                .contains("s3.example.com")
        )
    }

    @Test
    fun paramsMapRoundTripsThroughConfigKeys() {
        val params = SyncChannelParams(
            s3Endpoint = "https://minio.example.com",
            s3PathStyle = true,
            davBaseUrl = "https://dav.example.com/files/user",
            serverAllowInsecureHttp = true,
            assumeAtomicWrite = true,
            maxAttempts = 7
        )
        val map = params.toMap()
        assertEquals("https://minio.example.com", map["s3Endpoint"])
        assertEquals("true", map["s3PathStyle"])
        assertEquals("7", map["maxAttempts"])
        // 非秘密参数表中不得出现凭据字段。
        assertEquals(
            false,
            map.keys.any {
                it.contains("secret", ignoreCase = true) ||
                    it.contains("password", ignoreCase = true) ||
                    it.contains("token", ignoreCase = true)
            }
        )
    }

    @Test
    fun networkChannelCannotBypassProbeWithSingleWriterAck() {
        val weak = Capabilities(
            conditionalWrite = false, consistentList = true, atomicWrite = true
        )
        assertThrows(SyncException.Capability::class.java) {
            SyncChannels.requireWritable(weak, true, SyncChannel.S3)
        }
        assertThrows(SyncException.Capability::class.java) {
            SyncChannels.requireWritable(weak, true, SyncChannel.WEBDAV)
        }
        // 本地目录保留指纹绑定单写者降级；能力完整网络渠道放行。
        SyncChannels.requireWritable(weak, true, SyncChannel.LOCAL)
        SyncChannels.requireWritable(
            weak.copy(conditionalWrite = true), false, SyncChannel.S3
        )
    }
}
