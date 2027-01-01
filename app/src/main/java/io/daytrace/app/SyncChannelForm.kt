package io.daytrace.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

/**
 * 渠道配置表单状态。非秘密参数可预填已保存值；秘密字段（密钥/密码）
 * 只存内存状态、不进 rememberSaveable/偏好/日志，编辑已保存渠道时
 * 留空表示保留已保存凭据。
 */
internal class ChannelFormState(initial: SyncChannelParams) {
    var s3Endpoint by mutableStateOf(initial.s3Endpoint)
    var s3Region by mutableStateOf(initial.s3Region)
    var s3Bucket by mutableStateOf(initial.s3Bucket)
    var s3Prefix by mutableStateOf(initial.s3Prefix)
    var s3PathStyle by mutableStateOf(initial.s3PathStyle)
    var davBaseUrl by mutableStateOf(initial.davBaseUrl)
    var davUsername by mutableStateOf(initial.davUsername)
    var davPrefix by mutableStateOf(initial.davPrefix)
    var oneDrivePrefix by mutableStateOf(initial.oneDrivePrefix)
    var serverBaseUrl by mutableStateOf(initial.serverBaseUrl)
    var serverUsername by mutableStateOf(initial.serverUsername)
    var serverDeviceName by mutableStateOf(initial.serverDeviceName)
    var connectTimeoutMs by mutableStateOf(initial.connectTimeoutMs.toString())
    var readTimeoutMs by mutableStateOf(initial.readTimeoutMs.toString())
    var maxAttempts by mutableStateOf(initial.maxAttempts.toString())

    // 秘密字段：仅内存，绝不持久化到界面状态保存。
    var s3AccessKeyId by mutableStateOf("")
    var s3Secret by mutableStateOf("")
    var s3SessionToken by mutableStateOf("")
    var davPassword by mutableStateOf("")
    var serverPassword by mutableStateOf("")
    var serverSpaceName by mutableStateOf("")

    // OneDrive 登录状态（令牌在 Keystore 暂存/凭据存储中，
    // 表单只持有是否已登录，不持有令牌本身）。
    var oneDriveLoggedIn by mutableStateOf(false)

    fun toParams(): SyncChannelParams = SyncChannelParams(
        s3Endpoint = s3Endpoint.trim(),
        s3Region = s3Region.trim(),
        s3Bucket = s3Bucket.trim(),
        s3Prefix = s3Prefix.trim(),
        s3PathStyle = s3PathStyle,
        davBaseUrl = davBaseUrl.trim(),
        davUsername = davUsername.trim(),
        davPrefix = davPrefix.trim(),
        oneDrivePrefix = oneDrivePrefix.trim(),
        serverBaseUrl = serverBaseUrl.trim(),
        serverUsername = serverUsername.trim(),
        serverDeviceName = serverDeviceName.trim(),
        serverAllowInsecureHttp = false,
        allowInsecureLocalhost = false,
        connectTimeoutMs = connectTimeoutMs.toIntOrNull()?.coerceIn(1_000, 120_000)
            ?: 10_000,
        readTimeoutMs = readTimeoutMs.toIntOrNull()?.coerceIn(1_000, 600_000)
            ?: 60_000,
        maxAttempts = maxAttempts.toIntOrNull()?.coerceIn(1, 10) ?: 4
    )

    /**
     * 表单凭据与已保存凭据合并：表单非空覆盖，留空保留已保存值
     * （编辑渠道时不必重输密钥；新建时已保存为空则必须填写）。
     */
    fun credentials(
        channel: SyncChannel,
        existing: Map<String, String>
    ): Map<String, String> {
        val merged = existing.toMutableMap()
        fun put(key: String, value: String) {
            if (value.isNotBlank()) merged[key] = value.trim()
        }
        when (channel) {
            SyncChannel.S3 -> {
                put(SyncCredentialKeys.S3_ACCESS_KEY_ID, s3AccessKeyId)
                put(SyncCredentialKeys.S3_SECRET, s3Secret)
                put(SyncCredentialKeys.S3_SESSION_TOKEN, s3SessionToken)
            }
            SyncChannel.WEBDAV -> put(SyncCredentialKeys.DAV_PASSWORD, davPassword)
            // OneDrive 令牌由 OAuth 登录写入暂存/凭据存储，
            // existing 即当前令牌组，表单不增删。
            SyncChannel.ONEDRIVE -> Unit
            SyncChannel.SERVER, SyncChannel.LOCAL -> Unit
        }
        return merged
    }

    fun clearSecrets() {
        s3AccessKeyId = ""
        s3Secret = ""
        s3SessionToken = ""
        davPassword = ""
        serverPassword = ""
    }
}

/** WebDAV 服务商预设：只预填公开地址，不预置任何凭据。 */
internal object WebDavPresets {
    const val JIANGUOYUN_URL = "https://dav.jianguoyun.com/dav/"

    fun isJianguoyun(url: String): Boolean =
        url.trim().startsWith("https://dav.jianguoyun.com/")
}

/**
 * 向导「登录」步必填项检查，返回缺失项键（界面负责本地化文案）。
 * 只查非空，不校验格式；真正的连通与能力结论来自连接测试/探测，
 * 本检查通过不代表服务可用。本地目录不走登录步。
 */
internal fun channelLoginMissing(
    channel: SyncChannel,
    state: ChannelFormState
): List<String> {
    val missing = mutableListOf<String>()
    fun need(key: String, value: String) {
        if (value.isBlank()) missing += key
    }
    when (channel) {
        SyncChannel.SERVER -> {
            need("serverUrl", state.serverBaseUrl)
            need("username", state.serverUsername)
            need("password", state.serverPassword)
        }
        SyncChannel.S3 -> {
            need("endpoint", state.s3Endpoint)
            need("region", state.s3Region)
            need("bucket", state.s3Bucket)
            need("accessKeyId", state.s3AccessKeyId)
            need("secret", state.s3Secret)
        }
        SyncChannel.WEBDAV -> {
            need("davUrl", state.davBaseUrl)
            need("username", state.davUsername)
            need("appPassword", state.davPassword)
        }
        SyncChannel.ONEDRIVE -> {
            if (!state.oneDriveLoggedIn) missing += "oneDriveLogin"
        }
        SyncChannel.LOCAL -> Unit
    }
    return missing
}

@Composable
internal fun ChannelForm(
    channel: SyncChannel,
    state: ChannelFormState,
    enabled: Boolean,
    secretHint: String? = null,
    onOneDriveLogin: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    var advanced by remember(channel) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        when (channel) {
            SyncChannel.LOCAL -> Text(
                tr(
                    "本地目录并发写入不安全，请在设置中用本地备份。",
                    "本機目錄並行寫入不安全，請在設定中用本機備份。",
                    "Folders can't guarantee safe concurrent writes. Use local backup in Settings."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
            SyncChannel.SERVER -> {
                FormField(
                    tr("服务地址", "服務地址", "Server URL"),
                    state.serverBaseUrl, { state.serverBaseUrl = it }, enabled,
                    "https://sync.example.com"
                )
                FormField(
                    tr("用户名", "使用者名稱", "Username"),
                    state.serverUsername, { state.serverUsername = it }, enabled
                )
                FormField(
                    tr("密码（不保存）", "密碼（不保存）", "Password (not saved)"),
                    state.serverPassword, { state.serverPassword = it }, enabled,
                    password = true
                )
                FormField(
                    tr("本机设备名", "本機裝置名", "Device name"),
                    state.serverDeviceName, { state.serverDeviceName = it }, enabled,
                    tr("如：我的手机", "如：我的手機", "e.g. My phone")
                )
                Text(
                    tr(
                        "只保存设备令牌（Keystore 加密），不保存密码。明文 HTTP 仅限本机，公网用 HTTPS。",
                        "只保存裝置令牌（Keystore 加密），不保存密碼。明文 HTTP 僅限本機，公網用 HTTPS。",
                        "Only the device token is saved (Keystore-encrypted), never the password. Plain HTTP is loopback-only; use HTTPS publicly."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            SyncChannel.S3 -> {
                FormField(
                    tr("端点", "端點", "Endpoint"),
                    state.s3Endpoint, { state.s3Endpoint = it }, enabled,
                    "https://s3.amazonaws.com"
                )
                FormField(
                    tr("区域", "區域", "Region"),
                    state.s3Region, { state.s3Region = it }, enabled,
                    tr("如 us-east-1；R2 用 auto", "如 us-east-1；R2 用 auto", "e.g. us-east-1; R2 uses auto")
                )
                FormField(
                    tr("存储桶", "儲存桶", "Bucket"),
                    state.s3Bucket, { state.s3Bucket = it }, enabled
                )
                FormField(
                    tr("访问密钥 ID", "存取金鑰 ID", "Access key ID"),
                    state.s3AccessKeyId, { state.s3AccessKeyId = it }, enabled,
                    secretHint
                )
                FormField(
                    tr("访问密钥 Secret", "存取金鑰 Secret", "Secret access key"),
                    state.s3Secret, { state.s3Secret = it }, enabled,
                    secretHint, password = true
                )
                Text(
                    tr(
                        "请用最小权限、可吊销的密钥；Keystore 加密保存，不进偏好/备份。MinIO/R2/OSS/AWS 未真实验证，先连接测试。",
                        "請用最小權限、可撤銷的金鑰；Keystore 加密保存，不進偏好/備份。MinIO/R2/OSS/AWS 未真實驗證，先連線測試。",
                        "Use a least-privilege, revocable key; Keystore-encrypted, never in prefs or backups. MinIO/R2/OSS/AWS unverified on real services — test first."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            SyncChannel.WEBDAV -> {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        tr("服务商预设", "服務商預設", "Provider preset"),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    TextButton(
                        onClick = { state.davBaseUrl = WebDavPresets.JIANGUOYUN_URL },
                        enabled = enabled
                    ) {
                        Text(tr("坚果云", "堅果雲", "Jianguoyun"))
                    }
                }
                FormField(
                    tr("WebDAV 地址", "WebDAV 地址", "WebDAV URL"),
                    state.davBaseUrl, { state.davBaseUrl = it }, enabled,
                    WebDavPresets.JIANGUOYUN_URL
                )
                if (WebDavPresets.isJianguoyun(state.davBaseUrl)) {
                    Text(
                        tr(
                            "坚果云：用户名填登录邮箱；密码不是登录密码，须在坚果云网页「账户信息 → 安全选项 → 第三方应用管理」添加应用密码后填入。",
                            "堅果雲：使用者名稱填登入信箱；密碼不是登入密碼，須在堅果雲網頁「帳戶資訊 → 安全選項 → 第三方應用管理」新增應用密碼後填入。",
                            "Jianguoyun: username is your login email; the password is not your login password — create an app password under Account → Security → Third-party apps on the Jianguoyun website."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
                FormField(
                    tr("用户名", "使用者名稱", "Username"),
                    state.davUsername, { state.davUsername = it }, enabled
                )
                FormField(
                    tr("密码 / 应用密码", "密碼 / 應用密碼", "Password / app password"),
                    state.davPassword, { state.davPassword = it }, enabled,
                    secretHint, password = true
                )
                Text(
                    tr(
                        "推荐可吊销的应用密码；Keystore 加密保存。Nextcloud/坚果云未真实验证，先连接测试。",
                        "推薦可撤銷的應用密碼；Keystore 加密保存。Nextcloud/堅果雲未真實驗證，先連線測試。",
                        "App passwords recommended (revocable); Keystore-encrypted. Nextcloud/Jianguoyun unverified on real services — test first."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            SyncChannel.ONEDRIVE -> {
                Text(
                    tr(
                        "使用 Microsoft 账号登录，只申请应用专属目录权限（Files.ReadWrite.AppFolder），同步数据放在 OneDrive 的 Apps 文件夹下，应用看不到你的其他文件。令牌 Keystore 加密保存。",
                        "使用 Microsoft 帳號登入，只申請應用專屬目錄權限（Files.ReadWrite.AppFolder），同步資料放在 OneDrive 的 Apps 資料夾下，應用看不到你的其他檔案。令牌 Keystore 加密保存。",
                        "Sign in with a Microsoft account. Only app-folder access (Files.ReadWrite.AppFolder) is requested; sync data lives under Apps in OneDrive and the app can't see your other files. Tokens are Keystore-encrypted."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (state.oneDriveLoggedIn) {
                            tr("已登录 Microsoft 账号", "已登入 Microsoft 帳號", "Signed in to Microsoft")
                        } else {
                            tr("尚未登录", "尚未登入", "Not signed in")
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    TextButton(
                        onClick = { onOneDriveLogin?.invoke() },
                        enabled = enabled && onOneDriveLogin != null
                    ) {
                        Text(
                            if (state.oneDriveLoggedIn) {
                                tr("重新登录", "重新登入", "Sign in again")
                            } else {
                                tr("登录 Microsoft 账号", "登入 Microsoft 帳號", "Sign in with Microsoft")
                            }
                        )
                    }
                }
                Text(
                    tr(
                        "登录在系统浏览器完成；条件写能力以连接测试实测为准，未通过则暂停写入。真实账号尚未验证，先连接测试。",
                        "登入在系統瀏覽器完成；條件寫能力以連線測試實測為準，未通過則暫停寫入。真實帳號尚未驗證，先連線測試。",
                        "Sign-in happens in the system browser. Conditional-write support is decided by the connection test probe; writes pause if it fails. Unverified on real accounts — test first."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
        }
        if (channel != SyncChannel.LOCAL) {
            TextButton(
                onClick = { advanced = !advanced },
                enabled = enabled
            ) {
                Text(
                    if (advanced) {
                        tr("收起高级参数", "收起進階參數", "Hide advanced")
                    } else {
                        tr("高级参数", "進階參數", "Advanced")
                    }
                )
            }
            if (advanced) {
                when (channel) {
                    SyncChannel.S3 -> {
                        FormField(
                            tr("键前缀", "鍵前綴", "Key prefix"),
                            state.s3Prefix, { state.s3Prefix = it }, enabled
                        )
                        FormField(
                            tr("会话令牌（可空）", "工作階段令牌（可空）", "Session token (optional)"),
                            state.s3SessionToken, { state.s3SessionToken = it },
                            enabled, secretHint, password = true
                        )
                        FormSwitch(
                            tr("Path-style 地址", "Path-style 地址", "Path-style URLs"),
                            state.s3PathStyle, { state.s3PathStyle = it }, enabled
                        )
                    }
                    SyncChannel.WEBDAV -> FormField(
                        tr("子目录前缀", "子目錄前綴", "Subfolder prefix"),
                        state.davPrefix, { state.davPrefix = it }, enabled
                    )
                    SyncChannel.ONEDRIVE -> FormField(
                        tr("应用目录下子目录", "應用目錄下子目錄", "Subfolder in app folder"),
                        state.oneDrivePrefix, { state.oneDrivePrefix = it }, enabled
                    )
                    SyncChannel.SERVER, SyncChannel.LOCAL -> Unit
                }
                FormField(
                    tr("连接超时（毫秒）", "連線逾時（毫秒）", "Connect timeout (ms)"),
                    state.connectTimeoutMs, { state.connectTimeoutMs = it },
                    enabled, numeric = true
                )
                FormField(
                    tr("读取超时（毫秒）", "讀取逾時（毫秒）", "Read timeout (ms)"),
                    state.readTimeoutMs, { state.readTimeoutMs = it },
                    enabled, numeric = true
                )
                FormField(
                    tr("最大重试次数", "最大重試次數", "Max attempts"),
                    state.maxAttempts, { state.maxAttempts = it },
                    enabled, numeric = true
                )
            }
        }
    }
}

@Composable
private fun FormField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    enabled: Boolean,
    placeholder: String? = null,
    password: Boolean = false,
    numeric: Boolean = false
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        singleLine = true,
        enabled = enabled,
        visualTransformation = if (password) {
            PasswordVisualTransformation()
        } else {
            androidx.compose.ui.text.input.VisualTransformation.None
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = when {
                password -> KeyboardType.Password
                numeric -> KeyboardType.Number
                else -> KeyboardType.Text
            }
        ),
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun FormSwitch(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f).padding(end = 8.dp)
        )
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}
