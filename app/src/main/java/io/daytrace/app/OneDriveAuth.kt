package io.daytrace.app

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.widget.TextView
import io.daytrace.app.sync.OneDriveOAuth
import io.daytrace.app.sync.OneDriveTokens
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncException
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * OneDrive OAuth 登录接线：浏览器授权 → msauth:// 回调 →
 * 令牌暂存 → 向导创建/加入空间时转入每空间凭据存储。
 *
 * 安全边界：
 * - PKCE verifier 与 state 只存 Keystore 包装文件（与
 *   [SyncCredentialStore] 同格式、同机制），10 分钟过期、单次使用，
 *   回调时 state 常量时间比对；自定义 scheme 可能被其他应用抢注，
 *   state + PKCE 保证伪造回调换不到令牌。
 * - 授权码只在内存中短暂存在并立即兑换，不落盘、不入日志；
 *   access/refresh token 只存 Keystore 包装文件，绝不进普通偏好、
 *   数据库、备份与异常信息。暂存令牌在创建/加入成功后转入
 *   [SyncCredentialStore] 并清除暂存；退出空间时一并清除。
 * - 错误信息只保留分类与 OAuth 错误码，不回显 error_description
 *   原文（可能含账号信息）。
 */
internal object OneDriveAuthStaging {
    private const val PENDING_CONTEXT = "onedrive-pending-auth"
    private const val STAGED_CONTEXT = "onedrive-staged-tokens"
    private const val PENDING_TTL_MS = 10 * 60 * 1000L

    private fun dir(context: Context) = File(context.filesDir, "sync-credentials")

    private fun fileFor(context: Context, contextId: String): File = File(
        dir(context),
        sha256Hex(contextId.toByteArray()).take(32) + ".wrapped"
    )

    private fun saveWrapped(context: Context, contextId: String, values: Map<String, String>) {
        val plain = encodeCredentialMap(values.filterValues { it.isNotEmpty() })
        try {
            val wrapped = AndroidKeystoreWrapper(contextId).wrap(plain, contextId)
            val out = ByteArray(4 + wrapped.size)
            out[0] = (plain.size ushr 24).toByte()
            out[1] = (plain.size ushr 16).toByte()
            out[2] = (plain.size ushr 8).toByte()
            out[3] = plain.size.toByte()
            wrapped.copyInto(out, 4)
            val directory = dir(context)
            check(directory.mkdirs() || directory.isDirectory) { "无法创建凭据目录" }
            val target = fileFor(context, contextId)
            val tmp = File(directory, ".tmp-" + UUID.randomUUID())
            try {
                FileOutputStream(tmp).use { stream ->
                    stream.write(out)
                    stream.flush()
                    stream.fd.sync()
                }
                check(tmp.renameTo(target) || target.isFile) { "无法保存 OneDrive 登录状态" }
            } finally {
                tmp.delete()
            }
        } finally {
            SyncCrypto.wipe(plain)
        }
    }

    private fun loadWrapped(context: Context, contextId: String): Map<String, String>? {
        val file = fileFor(context, contextId)
        if (!file.isFile) return null
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            throw SyncException.Permanent("OneDrive 登录状态文件不可读，请重新登录", e)
        }
        if (bytes.size < 5 || bytes.size > 64 * 1024) {
            throw SyncException.Permanent("OneDrive 登录状态文件异常，请重新登录")
        }
        val plainLength = ((bytes[0].toInt() and 0xff) shl 24) or
            ((bytes[1].toInt() and 0xff) shl 16) or
            ((bytes[2].toInt() and 0xff) shl 8) or
            (bytes[3].toInt() and 0xff)
        if (plainLength !in 0..(64 * 1024)) {
            throw SyncException.Permanent("OneDrive 登录状态文件异常，请重新登录")
        }
        val plain = AndroidKeystoreWrapper(contextId)
            .unwrapSized(bytes.copyOfRange(4, bytes.size), contextId, plainLength)
        try {
            return decodeCredentialMap(plain)
        } catch (e: Exception) {
            throw SyncException.Permanent("OneDrive 登录状态文件损坏，请重新登录", e)
        } finally {
            SyncCrypto.wipe(plain)
        }
    }

    private fun deleteWrapped(context: Context, contextId: String) {
        fileFor(context, contextId).delete()
        runCatching { AndroidKeystoreWrapper(contextId).deleteKey() }
    }

    private fun errorPrefs(context: Context) =
        context.getSharedPreferences("onedrive_auth", Context.MODE_PRIVATE)

    /**
     * 开始登录：生成 PKCE/state 并保存待完成授权，返回浏览器
     * 授权 URL。调用方用 ACTION_VIEW 打开系统浏览器。
     */
    @Synchronized fun begin(context: Context): String {
        val (pending, url) = OneDriveOAuth.begin()
        saveWrapped(
            context, PENDING_CONTEXT,
            mapOf(
                "state" to pending.state,
                "codeVerifier" to pending.codeVerifier,
                "createdAt" to pending.createdAtEpochMilli.toString()
            )
        )
        errorPrefs(context).edit().remove("last_error").apply()
        return url
    }

    fun hasStagedTokens(context: Context): Boolean =
        fileFor(context, STAGED_CONTEXT).isFile

    /** 读取暂存令牌；无暂存返回 null，文件损坏抛 Permanent。 */
    fun stagedTokens(context: Context): OneDriveTokens? {
        val values = loadWrapped(context, STAGED_CONTEXT) ?: return null
        return oneDriveTokensFromCredentials(values)
    }

    fun saveStagedTokens(context: Context, tokens: OneDriveTokens) {
        saveWrapped(context, STAGED_CONTEXT, oneDriveTokensToCredentials(tokens))
    }

    /** 清除暂存令牌（转入空间凭据后、退出空间时）。 */
    fun clearStagedTokens(context: Context) {
        deleteWrapped(context, STAGED_CONTEXT)
    }

    /** 取走并清除最近一次登录错误（非秘密分类文案）。 */
    fun takeLastError(context: Context): String? {
        val prefs = errorPrefs(context)
        val error = prefs.getString("last_error", null)
        if (error != null) prefs.edit().remove("last_error").apply()
        return error
    }

    private fun recordError(context: Context, message: String) {
        errorPrefs(context).edit().putString("last_error", message).apply()
    }

    /**
     * 处理浏览器回调 URI：校验 scheme/host/path、state 与时效，
     * 用授权码兑换令牌并暂存。同步阻塞（含网络），调用方放
     * 后台线程。成功返回 true；失败记录分类错误并返回 false。
     * 待完成授权无论成败都清除（单次使用）。
     */
    fun handleCallback(context: Context, uri: Uri): Boolean {
        try {
            if (uri.scheme != "msauth" || uri.host != "io.daytrace.app" ||
                uri.path != "/callback"
            ) {
                recordError(context, "OneDrive 登录回调地址异常，请重新登录")
                return false
            }
            val pending = loadWrapped(context, PENDING_CONTEXT)
            if (pending == null) {
                recordError(context, "OneDrive 登录已失效（无待完成授权），请重新登录")
                return false
            }
            val createdAt = pending["createdAt"]?.toLongOrNull() ?: 0L
            if (System.currentTimeMillis() - createdAt !in 0L..PENDING_TTL_MS) {
                recordError(context, "OneDrive 登录超时，请重新登录")
                return false
            }
            val expectedState = pending["state"].orEmpty()
            val actualState = uri.getQueryParameter("state").orEmpty()
            val stateMatches = expectedState.isNotEmpty() &&
                MessageDigest.isEqual(
                    expectedState.toByteArray(Charsets.UTF_8),
                    actualState.toByteArray(Charsets.UTF_8)
                )
            if (!stateMatches) {
                recordError(context, "OneDrive 登录校验失败（state 不匹配），请重新登录")
                return false
            }
            // 错误或过期回调不能消耗另一次正常登录。只允许一个匹配的回调兑换。
            synchronized(this) {
                if (loadWrapped(context, PENDING_CONTEXT) != pending) return false
                deleteWrapped(context, PENDING_CONTEXT)
            }
            val oauthError = uri.getQueryParameter("error")
            if (oauthError != null) {
                recordError(
                    context,
                    if (oauthError == "access_denied") {
                        "已取消 OneDrive 授权"
                    } else {
                        "OneDrive 授权失败（" +
                            oauthError.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,64}")) }
                                .orEmpty() + "），请重新登录"
                    }
                )
                return false
            }
            val code = uri.getQueryParameter("code")?.takeIf { it.isNotBlank() }
            val verifier = pending["codeVerifier"]?.takeIf { it.isNotBlank() }
            if (code == null || verifier == null) {
                recordError(context, "OneDrive 登录回调缺少授权码，请重新登录")
                return false
            }
            val tokens = OneDriveOAuth.exchangeCode(code, verifier)
            saveStagedTokens(context, tokens)
            errorPrefs(context).edit().remove("last_error").apply()
            return true
        } catch (e: Exception) {
            recordError(
                context,
                e.message?.takeIf { it.isNotBlank() }
                    ?: "OneDrive 登录失败，请重新登录"
            )
            return false
        }
    }
}

/**
 * OAuth 回调接收 Activity（仅实验同步构建的清单声明；离线构建
 * 不声明此入口）。只处理 msauth://io.daytrace.app/callback，
 * 后台兑换令牌后立即 finish 回到主界面；不展示令牌与授权码。
 */
class OneDriveAuthActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = TextView(this).apply {
            text = "正在完成 OneDrive 登录…"
            textSize = 16f
            setPadding(64, 64, 64, 64)
        }
        setContentView(text)
        val data = intent?.data
        if (data == null) {
            finish()
            return
        }
        // 配置变更重建时同一回调只处理一次，避免重复兑换授权码
        // 把成功结果覆盖成错误。
        synchronized(OneDriveAuthActivity::class.java) {
            if (lastHandledData == data.toString()) {
                finish()
                return
            }
            lastHandledData = data.toString()
        }
        Thread {
            OneDriveAuthStaging.handleCallback(applicationContext, data)
            runOnUiThread { if (!isFinishing) finish() }
        }.start()
    }

    private companion object {
        @Volatile
        var lastHandledData: String? = null
    }
}
