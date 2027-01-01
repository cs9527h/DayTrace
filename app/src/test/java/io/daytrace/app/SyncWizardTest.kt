package io.daytrace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 同步向导渠道白名单、登录步必填检查与坚果云预设（纯逻辑，不触网络/Keystore）。 */
class SyncWizardTest {

    @Test
    fun wizardChannelsExcludeServerAndLocal() {
        assertEquals(
            listOf(SyncChannel.ONEDRIVE, SyncChannel.S3, SyncChannel.WEBDAV),
            syncWizardChannels
        )
        assertFalse(SyncChannel.fromId("server") != null)
        assertFalse(SyncChannel.fromId("local") != null)
    }

    @Test
    fun wizardChannelSanitizesStaleServerSelection() {
        assertEquals(SyncChannel.S3, syncWizardChannel(SyncChannel.S3.id))
        assertEquals(
            SyncChannel.WEBDAV, syncWizardChannel(SyncChannel.WEBDAV.id)
        )
        assertEquals(
            SyncChannel.ONEDRIVE, syncWizardChannel(SyncChannel.ONEDRIVE.id)
        )
        // 旧配置/界面保存状态、退出 server 空间后的残留选中，
        // 一律回落默认 OneDrive，server 表单不得在向导重现。
        assertEquals(
            SyncChannel.ONEDRIVE, syncWizardChannel("server")
        )
        assertEquals(
            SyncChannel.ONEDRIVE, syncWizardChannel("local")
        )
        assertEquals(SyncChannel.ONEDRIVE, syncWizardChannel(null))
        assertEquals(SyncChannel.ONEDRIVE, syncWizardChannel(""))
        assertEquals(SyncChannel.ONEDRIVE, syncWizardChannel("unknown"))
    }

    @Test
    fun jianguoyunPresetUrlAndDetection() {
        assertEquals("https://dav.jianguoyun.com/dav/", WebDavPresets.JIANGUOYUN_URL)
        assertTrue(WebDavPresets.isJianguoyun(WebDavPresets.JIANGUOYUN_URL))
        assertTrue(WebDavPresets.isJianguoyun(" https://dav.jianguoyun.com/dav/daytrace "))
        assertFalse(WebDavPresets.isJianguoyun("https://dav.example.com/dav/"))
        assertFalse(WebDavPresets.isJianguoyun(""))
    }

    @Test
    fun webDavLoginMissingListsAppPassword() {
        val state = ChannelFormState(SyncChannelParams())
        assertEquals(
            listOf("davUrl", "username", "appPassword"),
            channelLoginMissing(SyncChannel.WEBDAV, state)
        )
        state.davBaseUrl = WebDavPresets.JIANGUOYUN_URL
        state.davUsername = "user@example.com"
        assertEquals(
            listOf("appPassword"),
            channelLoginMissing(SyncChannel.WEBDAV, state)
        )
        state.davPassword = "app-password"
        assertTrue(channelLoginMissing(SyncChannel.WEBDAV, state).isEmpty())
    }

    @Test
    fun s3LoginMissing() {
        val state = ChannelFormState(SyncChannelParams())
        // 区域有默认值 us-east-1，不算缺失。
        assertEquals(
            listOf("endpoint", "bucket", "accessKeyId", "secret"),
            channelLoginMissing(SyncChannel.S3, state)
        )
    }

    @Test
    fun oneDriveLoginMissingUntilSignedIn() {
        val state = ChannelFormState(SyncChannelParams())
        assertEquals(
            listOf("oneDriveLogin"),
            channelLoginMissing(SyncChannel.ONEDRIVE, state)
        )
        state.oneDriveLoggedIn = true
        assertTrue(channelLoginMissing(SyncChannel.ONEDRIVE, state).isEmpty())
    }
}
