package io.daytrace.app.sync

import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 设备登记、撤销与数据密钥轮换（纯 Kotlin/JVM，实验实现，默认关闭）。
 *
 * 三类秘密互相独立，任一轮换不牵连其他：
 * - 渠道凭据（S3/WebDAV/服务端账号）：由渠道层管理，不在本模块；
 * - 设备私钥（EC P-256）：本机生成、私钥只以 Keystore 包装落盘，
 *   公钥登记在远端 `registry/<deviceId>.sync`；数据密钥以 ECIES
 *   方式包装给每台已登记设备（`keys/<deviceId>.sync`），设备凭
 *   自己的私钥取得当前世代数据密钥，不依赖旧数据密钥；
 * - 数据密钥（AES-256，带世代 epoch）：加密全部同步对象。
 *
 * 撤销真失效的边界（诚实标注）：
 * - 撤销 = 注册表记 revoked + 删除该设备的包装密钥对象。之后
 *   该设备无法取得轮换后的新数据密钥（包装对象不存在、私钥
 *   解不开别人的包装），诚实客户端在预检读到 revoked 即拒绝
 *   同步（见 SyncEngine 预检）。
 * - 但已获旧数据密钥的设备无法被远程抹除：它仍能解密撤销前
 *   的旧密文；若它同时还握有渠道凭据，技术上仍能向远端写入
 *   旧世代对象。因此撤销必须配合：①轮换数据密钥（新世代）；
 *   ②在渠道侧吊销该设备的渠道凭据；③必要时重加密远端对象
 *   （SyncEngine.reencryptRemote）。三步完成前不得宣称撤销已
 *   完全生效。注册表本身以数据密钥加密，撤销记录对无密钥者
 *   不可读；持有旧密钥的被撤销设备能读到自己的撤销记录，
 *   这是让诚实客户端停下来的依据，不是安全边界本身。
 *
 * 轮换中断可恢复：[publishRotation] 先逐台写新世代包装密钥与
 * 注册表，最后以清单（`keys/manifest.sync`，明文字段+校验和，
 * 不含秘密）条件写作为提交点。清单未推进前设备不切换世代；
 * 中断后重跑同一轮换幂等收敛。旧密文靠引擎的上一世代密钥
 * 回退解密保持可读，新写入用新密钥，远端重加密是独立显式步骤。
 */

/** 设备注册记录（registry/<deviceId>.sync，数据密钥加密存储）。 */
data class DeviceRegistration(
    val spaceId: String,
    val deviceId: String,
    /** 设备公钥 X.509 编码 Base64（EC P-256）。 */
    val publicKeyBase64: String,
    val revoked: Boolean,
    /** 登记/撤销时的数据密钥世代。 */
    val keyEpoch: Long,
    val wallTimeEpochMilli: Long
) {
    init {
        require(spaceId.isNotBlank()) { "spaceId 不得为空" }
        require(deviceId.isNotBlank()) { "deviceId 不得为空" }
        require(publicKeyBase64.isNotBlank()) { "publicKey 不得为空" }
        require(keyEpoch >= 1) { "keyEpoch 必须为正数" }
    }
}

/** 轮换清单（keys/manifest.sync，明文字段 + 校验和，不含秘密）。 */
data class KeyManifest(
    val spaceId: String,
    /** 已提交的当前数据密钥世代。 */
    val epoch: Long,
    /** 当前世代数据密钥的空间指纹（与空间元数据一致）。 */
    val fingerprint: String,
    /** 本世代已包装密钥的设备 ID 列表。 */
    val deviceIds: List<String>,
    val wallTimeEpochMilli: Long
) {
    init {
        require(spaceId.isNotBlank()) { "spaceId 不得为空" }
        require(epoch >= 1) { "epoch 必须为正数" }
        require(fingerprint.isNotBlank()) { "fingerprint 不得为空" }
    }
}

/** 包装密钥对象内容（keys/<deviceId>.sync，明文字段 + 校验和）。 */
data class WrappedDataKey(
    val spaceId: String,
    val deviceId: String,
    val epoch: Long,
    /** ECIES 临时公钥 X.509 编码 Base64。 */
    val ephemeralPublicKeyBase64: String,
    /** SyncCrypto 容器 Base64（包装后的数据密钥）。 */
    val wrappedBase64: String
) {
    init {
        require(spaceId.isNotBlank() && deviceId.isNotBlank()) { "spaceId/deviceId 不得为空" }
        require(epoch >= 1) { "epoch 必须为正数" }
    }
}

object SyncKeyLifecycle {

    const val REGISTRY_PREFIX: String = "registry/"
    const val KEYS_PREFIX: String = "keys/"
    const val MANIFEST_KEY: String = "keys/manifest.sync"

    private const val REGISTRY_HEADER = "DT-SYNC-DEVICE-REGISTRY 1"
    private const val WRAPPED_HEADER = "DT-SYNC-WRAPPED-KEY 1"
    private const val MANIFEST_HEADER = "DT-SYNC-KEY-MANIFEST 1"
    private const val WRAP_DOMAIN = "daytrace/sync/device-wrap/v1"

    fun registryKey(deviceId: String): String = "$REGISTRY_PREFIX$deviceId.sync"
    fun wrappedKeyKey(deviceId: String): String = "$KEYS_PREFIX$deviceId.sync"

    // ---- 设备密钥对（与数据密钥、渠道凭据独立） ----

    /** 生成设备 EC P-256 密钥对。私钥由调用方 Keystore 包装落盘。 */
    fun generateDeviceKeyPair(random: SecureRandom = SecureRandom()): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), random)
        return generator.generateKeyPair()
    }

    fun encodePublicKey(key: PublicKey): String =
        Base64.getEncoder().encodeToString(key.encoded)

    fun decodePublicKey(base64: String): PublicKey = try {
        KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(base64)))
    } catch (e: Exception) {
        throw SyncException.Integrity("设备公钥解码失败", e)
    }

    fun encodePrivateKey(key: PrivateKey): ByteArray = key.encoded.copyOf()

    fun decodePrivateKey(encoded: ByteArray): PrivateKey = try {
        KeyFactory.getInstance("EC")
            .generatePrivate(PKCS8EncodedKeySpec(encoded))
    } catch (e: Exception) {
        throw SyncException.Permanent("设备私钥不可用，请重新登记本机", e)
    }

    // ---- ECIES 包装：数据密钥 -> 指定设备 ----

    /**
     * 把 [dataKey] 包装给 [devicePublicKey] 对应的设备。临时密钥对
     * 每次随机生成，ECDH 共享秘密经 HMAC 派生包装密钥并绑定
     * spaceId/deviceId/epoch，包装对象被搬到其他设备/世代下
     * 必然解不开。
     */
    fun wrapDataKeyForDevice(
        spaceId: String,
        deviceId: String,
        epoch: Long,
        devicePublicKey: PublicKey,
        dataKey: ByteArray,
        random: SecureRandom = SecureRandom()
    ): WrappedDataKey {
        val ephemeral = generateDeviceKeyPair(random)
        val wrapKey = deriveWrapKey(
            ephemeral.private, devicePublicKey, spaceId, deviceId, epoch,
            ephemeral.public.encoded
        )
        try {
            val wrapped = SyncCrypto.encrypt(wrapKey, dataKey, wrappedKeyKey(deviceId))
            return WrappedDataKey(
                spaceId = spaceId,
                deviceId = deviceId,
                epoch = epoch,
                ephemeralPublicKeyBase64 = encodePublicKey(ephemeral.public),
                wrappedBase64 = Base64.getEncoder().encodeToString(wrapped)
            )
        } finally {
            SyncCrypto.wipe(wrapKey)
        }
    }

    /** 用设备私钥解开包装密钥；不匹配/篡改抛 [SyncException.Permanent]。 */
    fun unwrapDataKeyForDevice(
        wrapped: WrappedDataKey,
        devicePrivateKey: PrivateKey
    ): ByteArray {
        val wrapKey = deriveWrapKey(
            devicePrivateKey,
            decodePublicKey(wrapped.ephemeralPublicKeyBase64),
            wrapped.spaceId, wrapped.deviceId, wrapped.epoch,
            Base64.getDecoder().decode(wrapped.ephemeralPublicKeyBase64)
        )
        try {
            val container = try {
                Base64.getDecoder().decode(wrapped.wrappedBase64)
            } catch (e: IllegalArgumentException) {
                throw SyncException.Integrity("包装密钥对象损坏", e)
            }
            val dataKey = try {
                SyncCrypto.decrypt(wrapKey, container, wrappedKeyKey(wrapped.deviceId))
            } catch (e: SyncCrypto.SyncCryptoException) {
                throw SyncException.Permanent(
                    "包装密钥无法解开（设备不匹配或已被撤销）", e
                )
            }
            if (dataKey.size != SyncCrypto.DATA_KEY_BYTES) {
                SyncCrypto.wipe(dataKey)
                throw SyncException.Integrity("解包得到的数据密钥长度异常")
            }
            return dataKey
        } finally {
            SyncCrypto.wipe(wrapKey)
        }
    }

    private fun deriveWrapKey(
        privateKey: PrivateKey,
        publicKey: PublicKey,
        spaceId: String,
        deviceId: String,
        epoch: Long,
        ephemeralPublicEncoded: ByteArray
    ): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(publicKey, true)
        val shared = agreement.generateSecret()
        try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(shared, "HmacSHA256"))
            mac.update(WRAP_DOMAIN.toByteArray(StandardCharsets.UTF_8))
            mac.update(0)
            mac.update(spaceId.toByteArray(StandardCharsets.UTF_8))
            mac.update(0)
            mac.update(deviceId.toByteArray(StandardCharsets.UTF_8))
            mac.update(0)
            mac.update(epoch.toString().toByteArray(StandardCharsets.UTF_8))
            mac.update(0)
            mac.update(ephemeralPublicEncoded)
            return mac.doFinal()
        } finally {
            SyncCrypto.wipe(shared)
        }
    }

    // ---- 注册表读写 ----

    /**
     * 登记本机（或更新登记）：写注册记录 + 本机包装密钥。
     * 已被撤销的 deviceId 拒绝重新登记（须换新 deviceId 重新加入，
     * 防止撤销被同名登记绕过）。
     */
    fun registerDevice(
        adapter: SyncAdapter,
        spaceId: String,
        deviceId: String,
        publicKey: PublicKey,
        dataKey: ByteArray,
        epoch: Long,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): DeviceRegistration {
        val existing = readRegistration(adapter, spaceId, deviceId, dataKey)
        if (existing != null && existing.revoked) {
            throw SyncException.Permanent(
                "该设备已被撤销，不能以同一设备身份重新登记"
            )
        }
        if (existing != null) {
            if (existing.publicKeyBase64 != encodePublicKey(publicKey) || existing.keyEpoch != epoch) {
                throw SyncException.Integrity("设备公钥或世代已变更，拒绝覆盖登记")
            }
            return existing
        }
        val registration = DeviceRegistration(
            spaceId = spaceId,
            deviceId = deviceId,
            publicKeyBase64 = encodePublicKey(publicKey),
            revoked = false,
            keyEpoch = epoch,
            wallTimeEpochMilli = wallTimeEpochMilli
        )
        writeRegistration(adapter, registration, dataKey, null)
        writeWrappedKey(
            adapter,
            wrapDataKeyForDevice(spaceId, deviceId, epoch, publicKey, dataKey)
        )
        return registration
    }

    /**
     * 读取设备注册记录；不存在返回 null。记录存在但用当前/上一世代
     * 密钥都解不开时抛 [SyncException.Permanent]（fail-closed：
     * 可能是密钥已轮换到本机未知世代，暂停同步等待取新密钥，
     * 不得当作未登记放行）。
     */
    fun readRegistration(
        adapter: SyncAdapter,
        spaceId: String,
        deviceId: String,
        dataKey: ByteArray,
        previousDataKey: ByteArray? = null
    ): DeviceRegistration? {
        val key = registryKey(deviceId)
        val stored = adapter.get(key) ?: return null
        return checkedRegistration(stored, spaceId, deviceId, dataKey, previousDataKey)
    }

    private fun checkedRegistration(
        stored: StoredObject, spaceId: String, deviceId: String,
        dataKey: ByteArray, previousDataKey: ByteArray? = null
    ): DeviceRegistration {
        val key = registryKey(deviceId)
        val plain = decryptWithFallback(key, stored.bytes, dataKey, previousDataKey)
            ?: throw SyncException.Permanent(
                "设备注册记录无法解开（密钥可能已轮换），已暂停同步"
            )
        val registration = decodeRegistration(String(plain, StandardCharsets.UTF_8))
        if (registration.spaceId != spaceId || registration.deviceId != deviceId) {
            throw SyncException.Integrity("设备注册记录与空间/设备不一致，已隔离")
        }
        return registration
    }

    /**
     * 本机撤销检查（引擎预检调用）：注册记录显示已撤销抛
     * [SyncException.Permanent] 拒绝同步；未登记（旧空间）放行
     * 并返回 null。
     */
    fun requireDeviceActive(
        adapter: SyncAdapter,
        spaceId: String,
        deviceId: String,
        dataKey: ByteArray,
        previousDataKey: ByteArray? = null
    ): DeviceRegistration? {
        val registration =
            readRegistration(adapter, spaceId, deviceId, dataKey, previousDataKey)
        if (registration != null && registration.revoked) {
            throw SyncException.Permanent(
                "本机已被撤销同步资格，已停止同步；如需恢复请以新设备身份重新加入"
            )
        }
        return registration
    }

    /**
     * 撤销一台设备：注册表记 revoked（先写），再删除其包装密钥
     * 对象。之后该设备无法取得新世代密钥。注意文件头诚实边界：
     * 撤销须配合轮换 + 渠道凭据吊销才完全生效。
     * 未登记设备也可撤销（留下撤销记录，封死同名登记）。
     */
    fun revokeDevice(
        adapter: SyncAdapter,
        spaceId: String,
        targetDeviceId: String,
        targetPublicKeyBase64: String,
        dataKey: ByteArray,
        epoch: Long,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ) {
        val snapshot = adapter.get(registryKey(targetDeviceId))
        val existing = snapshot?.let { checkedRegistration(it, spaceId, targetDeviceId, dataKey) }
        if (existing != null && (existing.publicKeyBase64 != targetPublicKeyBase64 || existing.keyEpoch != epoch)) {
            throw SyncException.Integrity("设备信息发生变化，请重新核对")
        }
        val registration = DeviceRegistration(
            spaceId = spaceId,
            deviceId = targetDeviceId,
            publicKeyBase64 = existing?.publicKeyBase64 ?: targetPublicKeyBase64,
            revoked = true,
            keyEpoch = epoch,
            wallTimeEpochMilli = wallTimeEpochMilli
        )
        writeRegistration(adapter, registration, dataKey, snapshot)
        // 包装对象删除失败不回滚撤销记录：取密钥路径先查注册表
        // （有密钥可读时）且轮换不会再为它包装；删除尽力而为，
        // 失败留待下次撤销/轮换重试。
        runCatching { adapter.delete(wrappedKeyKey(targetDeviceId)) }
    }

    private fun writeRegistration(
        adapter: SyncAdapter,
        registration: DeviceRegistration,
        dataKey: ByteArray,
        existing: StoredObject?
    ) {
        val key = registryKey(registration.deviceId)
        val plain = encodeRegistration(registration).toByteArray(StandardCharsets.UTF_8)
        val bytes = SyncCrypto.encrypt(dataKey, plain, key)
        val result = adapter.putConditional(
            key, bytes, existing?.let { sha256Hex(it.bytes) }
        )
        if (result == null) {
            throw SyncException.Transient("设备注册记录条件写竞争，请重试")
        }
    }

    // ---- 包装密钥对象与清单 ----

    fun writeWrappedKey(adapter: SyncAdapter, wrapped: WrappedDataKey) {
        val key = wrappedKeyKey(wrapped.deviceId)
        val bytes = encodeWrapped(wrapped).toByteArray(StandardCharsets.UTF_8)
        val existing = adapter.get(key)
        val result = adapter.putConditional(
            key, bytes, existing?.let { sha256Hex(it.bytes) }
        )
        if (result == null) {
            throw SyncException.Transient("包装密钥条件写竞争，请重试")
        }
    }

    /** 读取包装密钥对象；不存在（未登记/已撤销）返回 null。 */
    fun readWrappedKey(
        adapter: SyncAdapter,
        spaceId: String,
        deviceId: String
    ): WrappedDataKey? {
        val stored = adapter.get(wrappedKeyKey(deviceId)) ?: return null
        val wrapped = decodeWrapped(String(stored.bytes, StandardCharsets.UTF_8))
        if (wrapped.spaceId != spaceId || wrapped.deviceId != deviceId) {
            throw SyncException.Integrity("包装密钥对象与空间/设备不一致，已隔离")
        }
        return wrapped
    }

    /**
     * 设备凭私钥取得当前世代数据密钥：包装对象不存在（已撤销或
     * 从未登记）抛 [SyncException.Permanent]；清单世代低于包装
     * 世代说明轮换未提交，同样拒绝切换（等待发布方完成或重跑）。
     * @return 世代 to 数据密钥（调用方用后清零）。
     */
    fun fetchDataKey(
        adapter: SyncAdapter,
        spaceId: String,
        deviceId: String,
        devicePrivateKey: PrivateKey
    ): Pair<Long, ByteArray> {
        val wrapped = readWrappedKey(adapter, spaceId, deviceId)
            ?: throw SyncException.Permanent(
                "本机没有可用的包装密钥（未登记或已被撤销），无法取得同步密钥"
            )
        val manifest = readManifest(adapter, spaceId)
        if (wrapped.epoch > (manifest?.epoch ?: 1L)) {
            throw SyncException.Transient(
                "密钥轮换尚未提交完成，请稍后重试"
            )
        }
        if (manifest != null && wrapped.epoch != manifest.epoch) {
            throw SyncException.Integrity("设备包装密钥世代与清单不一致")
        }
        val dataKey = unwrapDataKeyForDevice(wrapped, devicePrivateKey)
        if (manifest != null && wrapped.epoch == manifest.epoch &&
            SyncCrypto.spaceFingerprint(dataKey, spaceId) != manifest.fingerprint
        ) {
            SyncCrypto.wipe(dataKey)
            throw SyncException.Integrity("包装密钥与轮换清单指纹不一致，已隔离")
        }
        return wrapped.epoch to dataKey
    }

    /** 读取轮换清单；不存在返回 null。 */
    fun readManifest(adapter: SyncAdapter, spaceId: String): KeyManifest? {
        val stored = adapter.get(MANIFEST_KEY) ?: return null
        val manifest = decodeManifest(String(stored.bytes, StandardCharsets.UTF_8))
        if (manifest.spaceId != spaceId) {
            throw SyncException.Integrity("轮换清单与空间不一致，已隔离")
        }
        return manifest
    }

    /**
     * 发布一次轮换（中断可重跑、幂等收敛）：
     * 1. 为每台活跃设备写新世代包装密钥，并以新密钥重写其注册
     *    记录（旧世代设备读不到新注册表 → 预检 fail-closed 暂停，
     *    直到它凭私钥取到新密钥）；
     * 2. 删除被撤销设备的包装密钥对象（尽力而为）；
     * 3. 清单条件写推进世代——提交点。清单推进前设备不切换。
     * 任一步中断后以相同参数重跑即可；清单已是本世代且指纹
     * 一致时视为已提交，直接返回。
     */
    fun publishRotation(
        adapter: SyncAdapter,
        spaceId: String,
        activeDevices: List<DeviceRegistration>,
        revokedDeviceIds: List<String>,
        newDataKey: ByteArray,
        newEpoch: Long,
        currentKey: ByteArray,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): KeyManifest {
        require(activeDevices.isNotEmpty()) { "轮换至少保留一台活跃设备" }
        require(activeDevices.none { it.revoked }) { "活跃设备列表含已撤销设备" }
        val ids = activeDevices.map { it.deviceId }.sorted()
        require(ids.distinct().size == ids.size && ids.none { it in revokedDeviceIds })
        require(activeDevices.all { it.spaceId == spaceId })
        val fingerprint = SyncCrypto.spaceFingerprint(newDataKey, spaceId)
        val existing = adapter.get(MANIFEST_KEY)
        val current = existing?.let { decodeManifest(String(it.bytes, StandardCharsets.UTF_8)) }
        if (current != null) {
            if (current.spaceId != spaceId) throw SyncException.Integrity("清单空间不匹配")
            if (current.epoch > newEpoch) throw SyncException.Permanent("远端密钥世代已推进")
            if (current.epoch == newEpoch) {
                if (current.fingerprint != fingerprint || current.deviceIds != ids)
                    throw SyncException.Integrity("同世代轮换内容不一致，已隔离")
                return current
            }
            if (current.fingerprint != SyncCrypto.spaceFingerprint(currentKey, spaceId))
                throw SyncException.Integrity("原密钥与已发布清单不一致")
        }
        if (newEpoch != (current?.epoch ?: 1L) + 1 && !(current == null && newEpoch == 1L))
            throw SyncException.Permanent("拒绝跨越未验证的轮换世代")
        val manifest = KeyManifest(spaceId, newEpoch, fingerprint, ids, wallTimeEpochMilli)
        // 在首次改写设备记录前，以旧世代密钥认证本次变更。每个世代仅
        // 允许一个提议，超时重试只能续传同一指纹、空间、世代、成员集合。
        val key = rotationKey(newEpoch)
        val proof = SyncCrypto.encrypt(currentKey, proposal(manifest), key)
        if (!adapter.putIfAbsent(key, proof)) verifyRotation(adapter, manifest, currentKey)
        for (device in activeDevices) {
            val prior = adapter.get(registryKey(device.deviceId))
                ?: throw SyncException.Integrity("轮换期间登记缺失")
            val verified = checkedRegistration(prior, spaceId, device.deviceId, currentKey, newDataKey)
            if (verified.revoked || verified.publicKeyBase64 != device.publicKeyBase64 ||
                verified.keyEpoch !in (newEpoch - 1)..newEpoch
            ) throw SyncException.Integrity("轮换期间设备身份或状态变化")
            // 先对已核对的登记做 CAS，绝不能用临写前重新读取的未知版本作为条件。
            writeRegistration(
                adapter, verified.copy(keyEpoch = newEpoch, wallTimeEpochMilli = wallTimeEpochMilli),
                newDataKey, prior
            )
            writeWrappedKey(
                adapter, wrapDataKeyForDevice(
                    spaceId, device.deviceId, newEpoch,
                    decodePublicKey(verified.publicKeyBase64), newDataKey
                )
            )
        }
        for (deviceId in revokedDeviceIds) {
            val prior = adapter.get(registryKey(deviceId))
                ?: throw SyncException.Integrity("撤销登记缺失")
            val revoked = checkedRegistration(prior, spaceId, deviceId, currentKey, newDataKey)
            if (!revoked.revoked) throw SyncException.Integrity("尚未撤销该设备")
            writeRegistration(adapter, revoked.copy(keyEpoch = newEpoch), newDataKey, prior)
            adapter.delete(wrappedKeyKey(deviceId))
        }
        val bytes = encodeManifest(manifest).toByteArray(StandardCharsets.UTF_8)
        val result = adapter.putConditional(
            MANIFEST_KEY, bytes, existing?.let { sha256Hex(it.bytes) }
        )
        if (result == null) {
            val latest = readManifest(adapter, spaceId)
            if (latest != null && latest.epoch == newEpoch &&
                latest.fingerprint == fingerprint && latest.deviceIds == ids
            ) {
                return latest
            }
            throw SyncException.Transient("轮换清单条件写竞争，请重跑轮换发布")
        }
        return manifest
    }

    private fun rotationKey(epoch: Long) = "keys/rotation/$epoch.sync"
    private fun proposal(manifest: KeyManifest) =
        encodeManifest(manifest.copy(wallTimeEpochMilli = 0L)).toByteArray(StandardCharsets.UTF_8)

    /** 明文清单只作路由。自动采纳须先核验旧世代授权，不信任存储方声明。 */
    fun verifyRotation(adapter: SyncAdapter, manifest: KeyManifest, currentKey: ByteArray) {
        val key = rotationKey(manifest.epoch)
        val record = adapter.get(key) ?: throw SyncException.Permanent("缺少上一世代轮换授权")
        val approved = decryptWithFallback(key, record.bytes, currentKey, null)
        if (approved == null || !approved.contentEquals(proposal(manifest)))
            throw SyncException.Integrity("世代授权不一致，已停止切换")
    }

    // ---- 重加密路径 ----

    /**
     * 单对象重加密：旧密钥解、新密钥加密（分片容器保持分片）。
     * 引擎远端重加密与本地迁移共用；任一认证失败抛错不返回
     * 部分结果。
     */
    fun reencryptObjectBytes(
        oldDataKey: ByteArray,
        newDataKey: ByteArray,
        objectKey: String,
        bytes: ByteArray
    ): ByteArray {
        return if (isChunkedContainer(bytes)) {
            val plain = SyncChunkedCrypto.decrypt(oldDataKey, bytes, objectKey)
            try {
                SyncChunkedCrypto.encrypt(newDataKey, plain, objectKey)
            } finally {
                SyncCrypto.wipe(plain)
            }
        } else {
            val plain = SyncCrypto.decrypt(oldDataKey, bytes, objectKey)
            try {
                SyncCrypto.encrypt(newDataKey, plain, objectKey)
            } finally {
                SyncCrypto.wipe(plain)
            }
        }
    }

    /** 流式重加密（大附件）：分片解密直通分片加密，不全量载入。 */
    fun reencryptStream(
        oldDataKey: ByteArray,
        newDataKey: ByteArray,
        objectKey: String,
        input: InputStream,
        output: OutputStream
    ) {
        // 先窥探容器类型：分片容器以 DTC1 魔数开头。
        val head = ByteArray(4)
        var filled = 0
        while (filled < head.size) {
            val read = input.read(head, filled, head.size - filled)
            if (read < 0) break
            filled += read
        }
        val combined = java.io.SequenceInputStream(
            head.copyOf(filled).inputStream(), input
        )
        if (filled == 4 && isChunkedContainer(head)) {
            val pipeOut = java.io.PipedOutputStream()
            val pipeIn = java.io.PipedInputStream(pipeOut, 64 * 1024)
            var failure: Throwable? = null
            val writer = Thread {
                try {
                    SyncChunkedCrypto.decryptStream(oldDataKey, combined, pipeOut, objectKey)
                } catch (e: Throwable) {
                    failure = e
                } finally {
                    runCatching { pipeOut.close() }
                }
            }
            writer.start()
            try {
                SyncChunkedCrypto.encryptStream(newDataKey, pipeIn, output, objectKey)
            } finally {
                writer.join()
            }
            failure?.let {
                throw SyncCrypto.SyncCryptoException("流式重加密解密失败", it)
            }
        } else {
            val bytes = combined.readBytes()
            output.write(reencryptObjectBytes(oldDataKey, newDataKey, objectKey, bytes))
            output.flush()
        }
    }

    /** 是否为分片容器（DTC1 魔数）。 */
    fun isChunkedContainer(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 'D'.code.toByte() && bytes[1] == 'T'.code.toByte() &&
            bytes[2] == 'C'.code.toByte() && bytes[3] == '1'.code.toByte()

    private fun decryptWithFallback(
        key: String,
        bytes: ByteArray,
        dataKey: ByteArray,
        previousDataKey: ByteArray?
    ): ByteArray? {
        try {
            return SyncCrypto.decrypt(dataKey, bytes, key)
        } catch (_: SyncCrypto.SyncCryptoException) {
            // 落到上一世代回退。
        }
        if (previousDataKey != null) {
            try {
                return SyncCrypto.decrypt(previousDataKey, bytes, key)
            } catch (_: SyncCrypto.SyncCryptoException) {
                return null
            }
        }
        return null
    }

    // ---- 确定性文本编解码（与 SyncCodec 同构） ----

    fun encodeRegistration(registration: DeviceRegistration): String = withChecksum(
        listOf(
            REGISTRY_HEADER,
            "spaceId=${b64(registration.spaceId)}",
            "deviceId=${b64(registration.deviceId)}",
            "publicKey=${registration.publicKeyBase64}",
            "revoked=${if (registration.revoked) 1 else 0}",
            "keyEpoch=${registration.keyEpoch}",
            "wallTime=${registration.wallTimeEpochMilli}"
        )
    )

    fun decodeRegistration(text: String): DeviceRegistration {
        val fields = parseChecked(text, REGISTRY_HEADER)
        return try {
            DeviceRegistration(
                spaceId = unb64(fields.required("spaceId")),
                deviceId = unb64(fields.required("deviceId")),
                publicKeyBase64 = fields.required("publicKey"),
                revoked = fields.required("revoked") == "1",
                keyEpoch = fields.required("keyEpoch").toLong(),
                wallTimeEpochMilli = fields.required("wallTime").toLong()
            )
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("设备注册记录解码失败", e)
        }
    }

    fun encodeWrapped(wrapped: WrappedDataKey): String = withChecksum(
        listOf(
            WRAPPED_HEADER,
            "spaceId=${b64(wrapped.spaceId)}",
            "deviceId=${b64(wrapped.deviceId)}",
            "epoch=${wrapped.epoch}",
            "ephemeralPublicKey=${wrapped.ephemeralPublicKeyBase64}",
            "wrapped=${wrapped.wrappedBase64}"
        )
    )

    fun decodeWrapped(text: String): WrappedDataKey {
        val fields = parseChecked(text, WRAPPED_HEADER)
        return try {
            WrappedDataKey(
                spaceId = unb64(fields.required("spaceId")),
                deviceId = unb64(fields.required("deviceId")),
                epoch = fields.required("epoch").toLong(),
                ephemeralPublicKeyBase64 = fields.required("ephemeralPublicKey"),
                wrappedBase64 = fields.required("wrapped")
            )
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("包装密钥对象解码失败", e)
        }
    }

    fun encodeManifest(manifest: KeyManifest): String {
        val lines = mutableListOf(
            MANIFEST_HEADER,
            "spaceId=${b64(manifest.spaceId)}",
            "epoch=${manifest.epoch}",
            "fingerprint=${manifest.fingerprint}",
            "wallTime=${manifest.wallTimeEpochMilli}",
            "deviceCount=${manifest.deviceIds.size}"
        )
        manifest.deviceIds.forEachIndexed { i, id -> lines += "device.$i=${b64(id)}" }
        return withChecksum(lines)
    }

    fun decodeManifest(text: String): KeyManifest {
        val fields = parseChecked(text, MANIFEST_HEADER)
        return try {
            val count = fields.required("deviceCount").toInt()
            require(count >= 0) { "deviceCount 不得为负" }
            KeyManifest(
                spaceId = unb64(fields.required("spaceId")),
                epoch = fields.required("epoch").toLong(),
                fingerprint = fields.required("fingerprint"),
                deviceIds = (0 until count).map { unb64(fields.required("device.$it")) },
                wallTimeEpochMilli = fields.required("wallTime").toLong()
            )
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("轮换清单解码失败", e)
        }
    }

    private fun withChecksum(lines: List<String>): String {
        val body = lines.joinToString("\n")
        return body + "\nsha256=" + sha256Hex(body)
    }

    private fun parseChecked(text: String, header: String): Map<String, String> {
        val lines = text.trimEnd('\n', '\r').split("\n")
        if (lines.size < 2 || lines.first() != header) {
            throw SyncException.Integrity("对象头非法，期望 $header")
        }
        val checksumLine = lines.last()
        if (!checksumLine.startsWith("sha256=")) {
            throw SyncException.Integrity("对象缺少校验行")
        }
        val body = lines.dropLast(1).joinToString("\n")
        if (sha256Hex(body) != checksumLine.removePrefix("sha256=")) {
            throw SyncException.Integrity("对象校验和不符，数据已损坏")
        }
        val fields = LinkedHashMap<String, String>()
        for (line in lines.subList(1, lines.size - 1)) {
            val sep = line.indexOf('=')
            if (sep <= 0) throw SyncException.Integrity("字段行非法")
            fields[line.substring(0, sep)] = line.substring(sep + 1)
        }
        return fields
    }

    private fun Map<String, String>.required(key: String): String =
        this[key] ?: throw SyncException.Integrity("缺少字段: $key")

    private fun b64(value: String): String =
        Base64.getEncoder().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun unb64(value: String): String = try {
        String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8)
    } catch (e: IllegalArgumentException) {
        throw SyncException.Integrity("Base64 字段非法", e)
    }
}
