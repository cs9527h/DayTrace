package io.daytrace.app.sync

/**
 * 存储适配器抽象：引擎只依赖能力声明与本接口，不依赖渠道名称做分支判断。
 *
 * 对象模型是不可变键值存储：变更对象与附件本体都以 putIfAbsent 写入，
 * 已存在不等于成功——引擎必须读回校验摘要/认证与语义一致后才确认；
 * 条件写用于推进共享索引等需要防并发覆盖的场景。
 * 对象键只由随机 ID 与密钥化标识构成（changes/<changeId>、
 * blobs/<objectId>、index/head.sync、meta/space.sync、devices/<id>.sync），
 * 不包含正文、标签、日期等可推断内容；加密模式下附件键是 HMAC
 * 密钥化标识，绝不使用明文 SHA-256（见 SyncCrypto.blobObjectId）。
 */

/**
 * 同步失败分类，决定引擎对策：
 * - [Transient] 瞬时失败（网络抖动、限流、超时）：保留队列，退避重试。
 * - [Permanent] 永久失败（凭据失效、配额耗尽、协议版本过新）：暂停并提示用户，不做无意义重试。
 * - [Integrity] 完整性失败（校验和不符、对象损坏）：隔离该对象、保持本地数据不变，暂停相关拉取。
 * - [Capability] 能力不足（渠道不支持条件写等）：拒绝多设备写入，不静默降级。
 *
 * 错误信息只含 ID、计数与类别，禁止记录正文、图片内容、凭据与密钥。
 */
sealed class SyncException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {

    /** 瞬时失败，可重试；队列与变更内容保持不变。 */
    class Transient(message: String, cause: Throwable? = null) : SyncException(message, cause)

    /** 永久失败，重试无意义，需用户或升级处理。 */
    class Permanent(message: String, cause: Throwable? = null) : SyncException(message, cause)

    /** 完整性失败，远端或本地对象已损坏；不得用损坏数据覆盖完好副本。 */
    class Integrity(message: String, cause: Throwable? = null) : SyncException(message, cause)

    /** 渠道能力不满足安全同步要求。 */
    class Capability(message: String, cause: Throwable? = null) : SyncException(message, cause)
}

/**
 * 适配器能力声明。连接建立时与每次同步会话开始时由适配器给出；
 * 能力变化（如服务商下线条件写入）时引擎暂停同步并提示，而不是静默降级继续写。
 *
 * @property conditionalWrite 是否支持条件写入（putIfAbsent / putConditional 的
 *   If-None-Match、If-Match 或等价机制，且判定与写入原子完成）。
 * @property consistentList 列举是否强一致；最终一致时拉取结果只能作参考，
 *   不得误判「远端为空」。
 * @property atomicWrite 单对象写入是否原子（读者永不见半成品对象）。
 * @property rangeRead 是否支持 Range 读取（下载断点续传）。
 * @property maxObjectBytes 单对象大小上限（字节）；未知时用 [Long.MAX_VALUE]。
 */
data class Capabilities(
    val conditionalWrite: Boolean,
    val consistentList: Boolean,
    val atomicWrite: Boolean,
    val rangeRead: Boolean = false,
    val maxObjectBytes: Long = Long.MAX_VALUE
) {
    init {
        require(maxObjectBytes > 0) { "maxObjectBytes 必须为正数" }
    }

    /**
     * 是否可安全支撑多设备并发写入：条件写、强一致列举、原子写三者缺一不可。
     * 不满足时引擎拒绝推送（见 SyncEngine），或由上层显式降级为单设备模式并警告。
     */
    fun supportsMultiDeviceWrite(): Boolean =
        conditionalWrite && consistentList && atomicWrite

    /** 不满足多设备写安全时抛 [SyncException.Capability]，满足则无操作。 */
    fun requireMultiDeviceWrite() {
        if (!supportsMultiDeviceWrite()) {
            throw SyncException.Capability(
                "渠道能力不足以支撑多设备写入:" +
                    " conditionalWrite=$conditionalWrite" +
                    " consistentList=$consistentList" +
                    " atomicWrite=$atomicWrite"
            )
        }
    }

    companion object {
        /** 全部能力齐备（内存/本地目录适配器与合格对象存储）。 */
        val FULL: Capabilities = Capabilities(
            conditionalWrite = true,
            consistentList = true,
            atomicWrite = true,
            rangeRead = true
        )
    }
}

/**
 * 远端对象元信息。
 *
 * @property etag 对象版本标识，本实现约定为内容 SHA-256 十六进制；
 *   条件写以它为期望值。渠道无法提供时为 null，此时 putConditional 不可用。
 * @property lastModifiedEpochMilli 远端修改时间，仅展示与诊断，永不参与冲突判定。
 */
data class ObjectMeta(
    val key: String,
    val sizeBytes: Long,
    val etag: String? = null,
    val lastModifiedEpochMilli: Long? = null
)

/** 一个已读取的远端对象。字节数组按内容比较相等。 */
class StoredObject(
    val key: String,
    val bytes: ByteArray,
    val etag: String? = null
) {
    override fun equals(other: Any?): Boolean =
        other is StoredObject && key == other.key && etag == other.etag &&
            bytes.contentEquals(other.bytes)

    override fun hashCode(): Int =
        31 * (31 * key.hashCode() + (etag?.hashCode() ?: 0)) + bytes.contentHashCode()

    override fun toString(): String = "StoredObject(key=$key, size=${bytes.size}, etag=$etag)"
}

/**
 * 存储适配器接口。所有方法同步阻塞，调用方负责放到后台线程；
 * 失败以 [SyncException] 子类抛出，条件不满足以返回值表达（不是异常）。
 *
 * 键约束：非空、不用反斜杠、不以 / 开头、路径段不得为 . 或 ..（见 [validateSyncKey]）。
 */
interface SyncAdapter {

    /** 本适配器的能力声明。 */
    val capabilities: Capabilities

    /**
     * 仅当键不存在时写入（If-None-Match 等价语义）。
     * @return true 表示本次写入成功；false 表示对象已存在（内容未被覆盖）。
     *   false 本身不是成功证明：调用方必须读回校验既有对象与期望内容
     *   一致（摘要/认证/语义），不一致按完整性失败处理。
     */
    fun putIfAbsent(key: String, bytes: ByteArray): Boolean

    /** 读取对象；不存在返回 null。 */
    fun get(key: String): StoredObject?

    /** 读取对象元信息；不存在返回 null。上传前探测附件是否已存在用它，避免传本体。 */
    fun head(key: String): ObjectMeta?

    /**
     * 列举以 [prefix] 开头的全部对象元信息，按键字典序排序。
     * 强一致性由 [Capabilities.consistentList] 声明。
     */
    fun list(prefix: String): List<ObjectMeta>

    /**
     * 分页列举：返回键字典序中严格大于 [cursor]（null 表示从头）且以
     * [prefix] 开头的前 [limit] 项；[ListPage.nextCursor] 为本页最后一键，
     * 已穷尽时为 null。游标是键本身，不依赖偏移量，分页期间插入字典序
     * 更小的键不会让已翻页内容重复出现。默认实现基于 [list] 切片，
     * 渠道有原生分页时应覆写以避免全量列举。
     */
    fun listPage(prefix: String, cursor: String?, limit: Int): ListPage {
        require(limit > 0) { "limit 必须为正数" }
        val all = list(prefix).filter { cursor == null || it.key > cursor }
        val page = all.take(limit)
        return ListPage(page, if (all.size > limit) page.last().key else null)
    }

    /** 删除对象；@return true 表示删掉了已存在的对象，false 表示本来就不存在。 */
    fun delete(key: String): Boolean

    /**
     * 条件写入：仅当当前对象 etag 等于 [expectedEtag] 时才覆盖写入
     * （If-Match 等价语义）；[expectedEtag] 为 null 表示要求对象不存在。
     * @return 写入后的新 etag；条件不满足返回 null 且不改变远端内容。
     */
    fun putConditional(key: String, bytes: ByteArray, expectedEtag: String?): String?
}

/** 一页列举结果；[nextCursor] 为 null 表示已穷尽。 */
data class ListPage(
    val metas: List<ObjectMeta>,
    val nextCursor: String?
)

/**
 * 可选流式扩展：大附件分片加密后逐片传输，不把整个对象载入内存。
 * 不实现本接口的适配器仍走 [SyncAdapter] 的字节接口（引擎对大
 * 附件仍用分片容器，只是容器字节在内存中组装）。实现方须保证
 * [putStreamIfAbsent] 的「不存在才写」判定与写入原子，且失败时
 * 不留下可被读到的半成品对象。
 */
interface StreamingSyncAdapter : SyncAdapter {

    /**
     * 流式写入：仅当键不存在时写入 [openInput] 提供的内容。
     * [sizeBytes] 为内容总大小（未知传 -1）。
     * @return true 表示本次写入成功；false 表示对象已存在（未覆盖），
     *   调用方仍须读回校验既有对象。
     */
    fun putStreamIfAbsent(
        key: String,
        sizeBytes: Long,
        openInput: () -> java.io.InputStream
    ): Boolean

    /** 流式读取对象；不存在返回 null。调用方负责关闭返回的流。 */
    fun openStream(key: String): java.io.InputStream?
}

/**
 * 校验对象键合法性，防路径穿越与含糊键。非法键抛 [IllegalArgumentException]。
 * 适配器实现必须在任何文件/网络操作前调用它。
 */
fun validateSyncKey(key: String): String {
    require(key.isNotBlank()) { "对象键不得为空" }
    require(!key.startsWith("/")) { "对象键不得以 / 开头: $key" }
    require('\\' !in key) { "对象键不得含反斜杠: $key" }
    require(key.none { it.code < 0x20 }) { "对象键不得含控制字符" }
    for (segment in key.split("/")) {
        require(segment.isNotEmpty() && segment != "." && segment != "..") {
            "对象键路径段非法: $key"
        }
    }
    return key
}
