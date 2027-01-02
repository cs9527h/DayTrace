package io.daytrace.app

import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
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

    fun connected(params: SyncChannelParams) {
        oneDrivePrefix = params.oneDrivePrefix
        davPrefix = params.davPrefix
        s3Prefix = params.s3Prefix
        s3Region = params.s3Region
        s3PathStyle = params.s3PathStyle
        clearSecrets()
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
 * 只查非空，不校验格式；真正的连通与能力结论来自测试连接/探测，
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
                        "只保存设备令牌，不保存密码。明文 HTTP 仅限本机，公网用 HTTPS。",
                        "只保存裝置令牌，不保存密碼。明文 HTTP 僅限本機，公網用 HTTPS。",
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
                    tr("如 us-east-1；缤纷云 cn-east-1，R2 用 auto", "如 us-east-1；繽紛雲 cn-east-1，R2 用 auto", "e.g. us-east-1; Bitiful cn-east-1, R2 auto")
                )
                FormField(
                    tr("存储桶", "儲存桶", "Bucket"),
                    state.s3Bucket, { state.s3Bucket = it }, enabled
                )
                FormField(
                    tr("Access Key ID", "Access Key ID", "Access Key ID"),
                    state.s3AccessKeyId, { state.s3AccessKeyId = it }, enabled,
                    secretHint
                )
                FormField(
                    tr("Secret Access Key", "Secret Access Key", "Secret Access Key"),
                    state.s3Secret, { state.s3Secret = it }, enabled,
                    secretHint, password = true
                )
                Text(
                    tr(
                        "请用最小权限、可吊销的 Access Key，安全保存在本机。开启时会先测试读写，存储桶不存在会尝试自动新建。",
                        "請用最小權限、可撤銷的 Access Key，安全保存在本機。開啟時會先測試讀寫，儲存桶不存在會嘗試自動新建。",
                        "Use a least-privilege, revocable key. On setup we test read/write first and create the bucket if missing."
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
                        "推荐可吊销的应用密码，安全保存在本机。开启时会先测试读写，文件夹不存在会自动新建。",
                        "推薦可撤銷的應用密碼，安全保存在本機。開啟時會先測試讀寫，資料夾不存在會自動新建。",
                        "App passwords recommended. On setup we test read/write first and create the folder if missing."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            SyncChannel.ONEDRIVE -> {
                Text(
                    tr(
                        "登录后，拾光日记只能读写 OneDrive 里自己的文件夹，看不到你的其他文件。",
                        "登入後，拾光日記只能讀寫 OneDrive 裡自己的資料夾，看不到你的其他檔案。",
                        "After sign-in, DayTrace can only use its own OneDrive folder, not your other files."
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
                if (!state.oneDriveLoggedIn) Text(
                    tr(
                        "在浏览器中完成登录后，返回这里继续。",
                        "在瀏覽器中完成登入後，回到這裡繼續。",
                        "Sign in through your browser, then return here to continue."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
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
        Modifier.fillMaxWidth()
            .toggleable(checked, enabled = enabled, role = Role.Switch) { onChange(it) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(end = 8.dp)
        )
        PaperSwitch(checked, enabled)
    }
}
