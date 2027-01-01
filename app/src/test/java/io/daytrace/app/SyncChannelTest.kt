package io.daytrace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 渠道凭据编解码与单写者确认指纹（纯逻辑，不触 Keystore）。 */
class SyncChannelTest {

    @Test
    fun credentialMapRoundTripsSpecialCharacters() {
        val values = mapOf(
            SyncCredentialKeys.S3_SECRET to "a+b/c=\n秘密\t",
            SyncCredentialKeys.ONEDRIVE_ACCESS_TOKEN to "token-123"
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
            base.fingerprint(SyncChannel.S3),
            same.fingerprint(SyncChannel.S3)
        )
        assertNotEquals(
            base.fingerprint(SyncChannel.S3),
            moved.fingerprint(SyncChannel.S3)
        )
        // 指纹不含端点明文。
        assertEquals(
            false,
            base.fingerprint(SyncChannel.S3)
                .contains("s3.example.com")
        )
    }

    @Test fun noManualOverrideCanGrantWriteAccess() {
        val all = io.daytrace.app.sync.Capabilities.FULL
        SyncChannels.requireWritable(all)
        for (missing in listOf(all.copy(atomicWrite = false), all.copy(consistentList = false),
            all.copy(conditionalWrite = false))) {
            org.junit.Assert.assertThrows(io.daytrace.app.sync.SyncException.Capability::class.java) {
                SyncChannels.requireWritable(missing)
            }
        }
        check(SyncChannelParams().toMap().keys.none { it.startsWith("assume") })
    }

    @Test
    fun paramsMapRoundTripsThroughConfigKeys() {
        val params = SyncChannelParams(
            s3Endpoint = "https://minio.example.com",
            s3PathStyle = true,
            davBaseUrl = "https://dav.example.com/files/user",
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

    @Test fun networkChannelCannotBypassProbeWithSingleWriterAck() {
        val weak = io.daytrace.app.sync.Capabilities(false, true, true)
        org.junit.Assert.assertThrows(io.daytrace.app.sync.SyncException.Capability::class.java) {
            SyncChannels.requireWritable(weak)
        }
        // No overload can consume a legacy acknowledgement.
        check(SyncChannels::class.java.declaredMethods.filter { it.name == "requireWritable" }
            .all { it.parameterTypes.contentEquals(arrayOf(io.daytrace.app.sync.Capabilities::class.java)) })
    }

    @Test
    fun oneDriveParamsAndTokenCredentials() {
        val params = SyncChannelParams(oneDrivePrefix = "daytrace/v1")
        val map = params.toMap()
        assertEquals("daytrace/v1", map["oneDrivePrefix"])
        // 非秘密参数表中不得出现令牌字段。
        assertEquals(
            false,
            map.keys.any { it.contains("token", ignoreCase = true) }
        )
        // 指纹随子目录变化，不含位置明文。
        assertNotEquals(
            params.fingerprint(SyncChannel.ONEDRIVE),
            params.copy(oneDrivePrefix = "other/v1")
                .fingerprint(SyncChannel.ONEDRIVE)
        )
        // 令牌组与凭据 map 往返；缺 refresh 时返回 null 不猜测。
        val tokens = io.daytrace.app.sync.OneDriveTokens(
            "access-x", "refresh-x", 123456789L
        )
        val credentials = oneDriveTokensToCredentials(tokens)
        val restored = oneDriveTokensFromCredentials(credentials)!!
        assertEquals("access-x", restored.accessToken)
        assertEquals("refresh-x", restored.refreshToken)
        assertEquals(123456789L, restored.expiresAtEpochMilli)
        assertEquals(
            null,
            oneDriveTokensFromCredentials(
                credentials - SyncCredentialKeys.ONEDRIVE_REFRESH_TOKEN
            )
        )
        // 凭据编解码往返保留令牌特殊字符。
        assertEquals(
            credentials,
            decodeCredentialMap(encodeCredentialMap(credentials))
        )
    }

    @Test fun existingSecretsCannotFollowChangedDestination() {
        val saved = SyncChannelParams(davBaseUrl = "https://dav.example.org", davUsername = "a")
        saved.copy(maxAttempts = 2).requireSameDestination(SyncChannel.WEBDAV, saved)
        for (edited in listOf(saved.copy(davBaseUrl = "https://other.example.org"), saved.copy(davUsername = "b"))) {
            org.junit.Assert.assertThrows(io.daytrace.app.sync.SyncException.Permanent::class.java) {
                edited.requireSameDestination(SyncChannel.WEBDAV, saved)
            }
        }
    }
}
