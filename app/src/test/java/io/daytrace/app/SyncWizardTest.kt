package io.daytrace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 同步向导渠道白名单、登录步必填检查与坚果云预设（纯逻辑，不触网络/Keystore）。 */
class SyncWizardTest {

    @Test
    fun wizardChannelsExcludeServerAndLocal() {
        // 去掉自建服务器入口：向导只显示加密网盘 OneDrive / S3 /
        // WebDAV；本地目录写入暂停同样不进向导。server/local
        // 代码保留，已加入空间不走此白名单。
        assertEquals(
            listOf(SyncChannel.ONEDRIVE, SyncChannel.S3, SyncChannel.WEBDAV),
            syncWizardChannels
        )
        assertFalse(SyncChannel.SERVER in syncWizardChannels)
        assertFalse(SyncChannel.LOCAL in syncWizardChannels)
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
            SyncChannel.ONEDRIVE, syncWizardChannel(SyncChannel.SERVER.id)
        )
        assertEquals(
            SyncChannel.ONEDRIVE, syncWizardChannel(SyncChannel.LOCAL.id)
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
    fun serverAndS3LoginMissing() {
        val state = ChannelFormState(SyncChannelParams())
        assertEquals(
            listOf("serverUrl", "username", "password"),
            channelLoginMissing(SyncChannel.SERVER, state)
        )
        // 区域有默认值 us-east-1，不算缺失。
        assertEquals(
            listOf("endpoint", "bucket", "accessKeyId", "secret"),
            channelLoginMissing(SyncChannel.S3, state)
        )
        state.serverBaseUrl = "https://sync.example.com"
        state.serverUsername = "user"
        state.serverPassword = "secret"
        assertTrue(channelLoginMissing(SyncChannel.SERVER, state).isEmpty())
        assertTrue(channelLoginMissing(SyncChannel.LOCAL, state).isEmpty())
    }

    @Test
    fun webDavDefaultPrefixIsIsolatedFolder() {
        // 与 OneDrive/S3 一致：默认隔离子目录，不散落在网盘根目录。
        assertEquals("daytrace/v1", SyncChannelParams().davPrefix)
        assertEquals("daytrace/v1", ChannelFormState(SyncChannelParams()).davPrefix)
    }

    @Test
    fun syncProblemTextIsHumanAndActionable() {
        val dav401 = syncProblemText(
            io.daytrace.app.sync.SyncException.Permanent("WebDAV GET: HTTP 401"),
            SyncChannel.WEBDAV
        )
        assertTrue(dav401.contains("应用密码"))
        val s3Key = syncProblemText(
            io.daytrace.app.sync.SyncException.Permanent(
                "S3 PUT: 请求被拒绝 (HTTP 403 code=InvalidAccessKeyId)"),
            SyncChannel.S3
        )
        assertTrue(s3Key.contains("Access Key"))
        val davCap = syncProblemText(
            io.daytrace.app.sync.SyncException.Capability("conditionalWrite=false"),
            SyncChannel.WEBDAV
        )
        assertTrue(davCap.contains("防覆盖"))
        assertFalse(davCap.contains("conditionalWrite"))
        val bucket = syncProblemText(
            io.daytrace.app.sync.SyncException.Permanent("存储桶名已被占用，请换一个桶名后重试"),
            SyncChannel.S3
        )
        assertTrue(bucket.contains("换一个桶名"))
        val od401 = syncProblemText(
            io.daytrace.app.sync.SyncException.Permanent(
                "OneDrive GET: OneDrive 登录已失效，请重新登录 (HTTP 401)"),
            SyncChannel.ONEDRIVE
        )
        assertTrue(od401.contains("重新登录"))
        val odCap = syncProblemText(
            io.daytrace.app.sync.SyncException.Capability("conditionalWrite=false"),
            SyncChannel.ONEDRIVE
        )
        assertTrue(odCap.contains("OneDrive"))
        assertTrue(odCap.contains("本机日记不受影响"))
        assertFalse(odCap.contains("conditionalWrite"))
        val odQuota = syncProblemText(
            io.daytrace.app.sync.SyncException.Permanent(
                "OneDrive PUT: OneDrive 存储空间不足 (HTTP 507)"),
            SyncChannel.ONEDRIVE
        )
        assertTrue(odQuota.contains("空间不足"))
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
