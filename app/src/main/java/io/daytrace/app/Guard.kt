package io.daytrace.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.*
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

// Access control only. This verifier is deliberately independent of data and backup keys.
class Guard(val activity:FragmentActivity) {
    val prefs = activity.getSharedPreferences("privacy",0)
    val enabled get() = prefs.contains("verifier")
    val secure get() = prefs.getBoolean("secure",false)
    val hide get() = prefs.getBoolean("hide",true)
    val delay get() = prefs.getInt("delay",0)
    val biometric get() = prefs.getBoolean("biometric",false)
    val available get() = BiometricManager.from(activity).canAuthenticate(
        BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
    private val alias = "io.daytrace.guard.v1"

    private fun verifier(password:String,salt:ByteArray,create:Boolean):ByteArray {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = keyStore.getKey(alias,null) ?: run {
            check(create)
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256,"AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_SIGN)
                .setDigests(KeyProperties.DIGEST_SHA256).build())
            generator.generateKey()
        }
        val spec = PBEKeySpec(password.toCharArray(),salt,600000,256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try { return Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(bytes) }
            finally { bytes.fill(0) }
        } finally { spec.clearPassword() }
    }

    suspend fun enable(password:String) = withContext(Dispatchers.IO) {
        require(password.length in 6..128 && password.isNotBlank())
        val salt = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val record = salt + verifier(password,salt,true)
        check(prefs.edit().putString("verifier", Base64.encodeToString(record,Base64.NO_WRAP))
            .putBoolean("pin",password.all { it in '0'..'9' }).putBoolean("hide",true)
            .putBoolean("biometric",false).commit())
    }

    suspend fun checkPassword(password:String):Boolean = withContext(Dispatchers.IO) {
        val record = Base64.decode(requireNotNull(prefs.getString("verifier",null)),Base64.NO_WRAP)
        require(record.size == 56)
        MessageDigest.isEqual(record.copyOfRange(24,56),verifier(password,record.copyOf(24),false))
    }
    suspend fun disable() = withContext(Dispatchers.IO) {
        check(prefs.edit().remove("verifier").remove("biometric").remove("pin").commit())
    }
}

@Composable
private fun SecretInput(value:String, update:(String)->Unit, label:String, pin:Boolean = false,
                        onDone: (() -> Unit)? = null) {
    OutlinedTextField(value,{ if (it.length <= 128) update(it) },label={Text(label)},singleLine=true, shape=JournalStyle.field,
        keyboardOptions=KeyboardOptions(keyboardType=if(pin) KeyboardType.NumberPassword else KeyboardType.Password,
            imeAction=if (onDone == null) ImeAction.Default else ImeAction.Done),
        keyboardActions=androidx.compose.foundation.text.KeyboardActions(onDone={ onDone?.invoke() }),
        visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
}

@Composable
fun Unlock(guard:Guard, unlocked:()->Unit) {
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var biometricError by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val title = tr("解锁拾光日记","解鎖拾光日記","Unlock DayTrace")
    val cancel = tr("取消","取消","Cancel")
    val prompt = remember {
        BiometricPrompt(guard.activity,ContextCompat.getMainExecutor(guard.activity),
            object:BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result:BiometricPrompt.AuthenticationResult) {
                    if (guard.biometric && !guard.activity.isFinishing) unlocked()
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    // A failed or locked-out prompt used to close in silence,
                    // leaving the button looking unresponsive. Cancelling is
                    // the user's own choice and needs no error.
                    if (errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                        errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.ERROR_CANCELED) biometricError = true
                }
            })
    }
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
        .padding(32.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
        DayStamp(Modifier.size(61.dp))
        Spacer(Modifier.height(15.dp))
        Text(title,style=MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(24.dp))
        fun submit() {
            if (password.isEmpty() || busy) return
            busy=true
            val input=password
            password=""
            scope.launch {
                try {
                    if (guard.checkPassword(input)) unlocked()
                    else { error=true; delay(1500) }
                } catch(e:Exception) { error=true }
                finally { busy=false }
            }
        }
        Box(Modifier.widthIn(max=400.dp)) {
            SecretInput(password,{password=it},tr("密码或 PIN","密碼或 PIN","Password or PIN"),
                guard.prefs.getBoolean("pin",false)) { submit() }
        }
        if(error) Text(tr("无法解锁，请核对密码和设备密钥。","無法解鎖，請核對密碼和裝置金鑰。","Check the password and device key."),
            color=MaterialTheme.colorScheme.error, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.padding(top = 10.dp))
        if(biometricError) Text(tr("生物识别未通过，请重试或输入密码。","生物辨識未通過，請重試或輸入密碼。","Biometrics did not pass. Try again or enter your password."),
            color=MaterialTheme.colorScheme.error, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.padding(top = 10.dp))
        Spacer(Modifier.height(16.dp))
        Button(enabled=password.isNotEmpty() && !busy,onClick={ submit() },
            modifier = Modifier.widthIn(min = 160.dp).heightIn(min = 48.dp)) {
            Text(if(busy) "…" else tr("解锁","解鎖","Unlock"))
        }
        if(guard.biometric && guard.available) TextButton({
            biometricError = false
            prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle(title)
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .setNegativeButtonText(cancel).build())
        }) { Text(tr("生物识别","生物辨識","Biometrics")) }
    }
    }
}

@Composable
fun ConfigureLock(guard:Guard, done:()->Unit, fail:(Throwable)->Unit) {
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val existing = remember { guard.enabled }
    PaperDialog(onDismissRequest={ if(!busy) done() },
        title={ Text(if(existing) tr("关闭应用锁","關閉應用鎖","Disable lock") else tr("设置应用锁","設定應用鎖","Set up lock")) },
        text={ Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(tr("应用锁不加密数据库。密码或设备密钥丢失可能导致无法解锁，请先备份。","應用鎖不加密資料庫。密碼或裝置金鑰遺失可能導致無法解鎖，請先備份。","The database remains unencrypted. Back up first. Losing your password or device key can lock you out."))
            SecretInput(password,{password=it},tr("密码或 PIN，至少 6 位","密碼或 PIN，至少 6 位","Password or PIN, 6+ characters"))
            if(!existing) SecretInput(repeat,{repeat=it},tr("再输入一次","再輸入一次","Confirm"))
            if(error) Text(tr("密码不符","密碼不符","Incorrect password"),color=MaterialTheme.colorScheme.error)
        } },
        confirmButton={ TextButton(enabled=!busy && password.length>=6 && password.isNotBlank() && (existing || password==repeat),
            onClick={
                busy=true
                scope.launch {
                    try {
                        if (existing && !guard.checkPassword(password)) error=true
                        else {
                            if(existing) guard.disable() else guard.enable(password)
                            done()
                        }
                    } catch(e:Exception) { fail(e) }
                    finally { busy=false }
                }
            }) {Text(if(busy) "…" else tr("确认","確認","Confirm"))} },
        dismissButton={TextButton(done,enabled=!busy){Text(tr("取消","取消","Cancel"))}})
}
