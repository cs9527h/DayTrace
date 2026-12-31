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
    var serverBaseUrl by mutableStateOf(initial.serverBaseUrl)
    var serverUsername by mutableStateOf(initial.serverUsername)
    var serverDeviceName by mutableStateOf(initial.serverDeviceName)
    var serverAllowInsecureHttp by mutableStateOf(initial.serverAllowInsecureHttp)
    var assumeConditionalWrite by mutableStateOf(initial.assumeConditionalWrite)
    var assumeConsistentList by mutableStateOf(initial.assumeConsistentList)
    var assumeAtomicWrite by mutableStateOf(initial.assumeAtomicWrite)
    var assumeRangeRead by mutableStateOf(initial.assumeRangeRead)
    var allowInsecureLocalhost by mutableStateOf(initial.allowInsecureLocalhost)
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

    fun toParams(): SyncChannelParams = SyncChannelParams(
        s3Endpoint = s3Endpoint.trim(),
        s3Region = s3Region.trim(),
        s3Bucket = s3Bucket.trim(),
        s3Prefix = s3Prefix.trim(),
        s3PathStyle = s3PathStyle,
        davBaseUrl = davBaseUrl.trim(),
        davUsername = davUsername.trim(),
        davPrefix = davPrefix.trim(),
        serverBaseUrl = serverBaseUrl.trim(),
        serverUsername = serverUsername.trim(),
        serverDeviceName = serverDeviceName.trim(),
        serverAllowInsecureHttp = serverAllowInsecureHttp,
        assumeConditionalWrite = assumeConditionalWrite,
        assumeConsistentList = assumeConsistentList,
        assumeAtomicWrite = assumeAtomicWrite,
        assumeRangeRead = assumeRangeRead,
        allowInsecureLocalhost = allowInsecureLocalhost,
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

@Composable
internal fun ChannelForm(
    channel: SyncChannel,
    state: ChannelFormState,
    enabled: Boolean,
    secretHint: String? = null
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
                    "选择一个本机目录存放加密后的同步对象，可配合网盘/Syncthing 在设备间搬运。目录无法保证多设备同时写入安全。",
                    "選擇一個本機目錄存放加密後的同步物件，可配合網盤/Syncthing 在裝置間搬運。目錄無法保證多裝置同時寫入安全。",
                    "Pick a local folder for encrypted sync objects. Folders cannot guarantee safe simultaneous multi-device writes."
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
                    tr("密码（仅登录用，不保存）", "密碼（僅登入用，不保存）", "Password (login only, not saved)"),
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
                        "登录后只保存设备令牌（Keystore 加密），密码不保存。明文 HTTP 仅限本机地址，公网请用 HTTPS 反代。",
                        "登入後只保存裝置令牌（Keystore 加密），密碼不保存。明文 HTTP 僅限本機地址，公網請用 HTTPS 反代。",
                        "Only the device token is saved (Keystore-encrypted); the password is not. Plain HTTP is loopback-only."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            SyncChannel.S3 -> {
                FormField(
                    tr("端点 Endpoint", "端點 Endpoint", "Endpoint"),
                    state.s3Endpoint, { state.s3Endpoint = it }, enabled,
                    "https://s3.amazonaws.com"
                )
                FormField(
                    tr("区域 Region", "區域 Region", "Region"),
                    state.s3Region, { state.s3Region = it }, enabled,
                    tr("如 us-east-1；R2 用 auto", "如 us-east-1；R2 用 auto", "e.g. us-east-1; R2 uses auto")
                )
                FormField(
                    tr("存储桶 Bucket", "儲存桶 Bucket", "Bucket"),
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
                        "请使用最小权限、可单独吊销的访问密钥。密钥经 Keystore 加密保存，不进偏好与备份。MinIO/R2/OSS/AWS 尚未真实验证，请先连接测试。",
                        "請使用最小權限、可單獨吊銷的存取金鑰。金鑰經 Keystore 加密保存，不進偏好與備份。MinIO/R2/OSS/AWS 尚未真實驗證，請先連線測試。",
                        "Use a least-privilege, revocable key. Stored Keystore-encrypted. MinIO/R2/OSS/AWS are not yet verified against real services; test first."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            SyncChannel.WEBDAV -> {
                FormField(
                    tr("WebDAV 地址", "WebDAV 地址", "WebDAV URL"),
                    state.davBaseUrl, { state.davBaseUrl = it }, enabled,
                    "https://dav.example.com/remote.php/dav/files/user/DayTrace"
                )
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
                        "推荐应用密码（Nextcloud 应用密码、坚果云第三方应用密码），可单独吊销。密码经 Keystore 加密保存。Nextcloud/坚果云尚未真实验证，请先连接测试。",
                        "推薦應用密碼（Nextcloud 應用密碼、堅果雲第三方應用密碼），可單獨吊銷。密碼經 Keystore 加密保存。Nextcloud/堅果雲尚未真實驗證，請先連線測試。",
                        "App passwords recommended (revocable). Stored Keystore-encrypted. Nextcloud/Jianguoyun are not yet verified against real services; test first."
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
                            tr("键前缀 Prefix", "鍵前綴 Prefix", "Key prefix"),
                            state.s3Prefix, { state.s3Prefix = it }, enabled
                        )
                        FormField(
                            tr("会话令牌（临时凭据，可空）", "工作階段令牌（暫時憑證，可空）", "Session token (optional)"),
                            state.s3SessionToken, { state.s3SessionToken = it },
                            enabled, secretHint, password = true
                        )
                        FormSwitch(
                            tr("Path-style 地址（MinIO 等）", "Path-style 地址（MinIO 等）", "Path-style URLs (MinIO etc.)"),
                            state.s3PathStyle, { state.s3PathStyle = it }, enabled
                        )
                    }
                    SyncChannel.WEBDAV -> FormField(
                        tr("子目录前缀", "子目錄前綴", "Subfolder prefix"),
                        state.davPrefix, { state.davPrefix = it }, enabled
                    )
                    SyncChannel.SERVER -> FormSwitch(
                        tr(
                            "允许明文 HTTP（仅局域网自测，令牌明文传输）",
                            "允許明文 HTTP（僅區域網路自測，令牌明文傳輸）",
                            "Allow plain HTTP (LAN testing only; token in clear)"
                        ),
                        state.serverAllowInsecureHttp,
                        { state.serverAllowInsecureHttp = it }, enabled
                    )
                    SyncChannel.LOCAL -> Unit
                }
                if (channel == SyncChannel.S3 || channel == SyncChannel.WEBDAV) {
                    Text(
                        tr(
                            "能力声明：默认靠连接测试实测；仅在你确认服务支持时才勾选，勾选后探测不会降级该项，你为此担责。WebDAV 原子写无法探测证明，不勾选则只能单写者降级。",
                            "能力聲明：預設靠連線測試實測；僅在你確認服務支援時才勾選，勾選後探測不會降級該項，你為此擔責。WebDAV 原子寫無法探測證明，不勾選則只能單寫者降級。",
                            "Capability claims: probed by default; tick only what you have confirmed. WebDAV atomic write cannot be probed."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                    FormSwitch(
                        tr("声明支持条件写", "聲明支援條件寫", "Claim conditional write"),
                        state.assumeConditionalWrite,
                        { state.assumeConditionalWrite = it }, enabled
                    )
                    FormSwitch(
                        tr("声明列举强一致", "聲明列舉強一致", "Claim consistent listing"),
                        state.assumeConsistentList,
                        { state.assumeConsistentList = it }, enabled
                    )
                    if (channel == SyncChannel.WEBDAV) {
                        FormSwitch(
                            tr("声明单对象原子写", "聲明單物件原子寫", "Claim atomic write"),
                            state.assumeAtomicWrite,
                            { state.assumeAtomicWrite = it }, enabled
                        )
                    }
                    FormSwitch(
                        tr("声明支持 Range 读取", "聲明支援 Range 讀取", "Claim range reads"),
                        state.assumeRangeRead,
                        { state.assumeRangeRead = it }, enabled
                    )
                    FormSwitch(
                        tr(
                            "允许 http://localhost（仅本地测试）",
                            "允許 http://localhost（僅本機測試）",
                            "Allow http://localhost (local testing only)"
                        ),
                        state.allowInsecureLocalhost,
                        { state.allowInsecureLocalhost = it }, enabled
                    )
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
