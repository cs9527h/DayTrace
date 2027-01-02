package io.daytrace.app.sync

/** Only bounded protocol labels can cross from a transport error into a UI report. */
data class SyncProblem(
    val operation: String,
    val http: Int?,
    val incompleteRemote: Boolean,
    val retryable: Boolean
) {
    fun diagnostic(stage: String) = listOfNotNull(
        stage, operation, http?.let { "HTTP $it" }
    ).joinToString(" · ")

    companion object {
        private val op = Regex("""(?:OneDrive|S3|WebDAV) (?:GET|HEAD|PUT|DELETE|LIST|MKDIR|POST|approot|createUploadSession|CreateBucket|multipart)(?:\([a-zA-Z]+\))?""")
        private val status = Regex("""HTTP[ (]+([1-5][0-9]{2})\b""")
        fun from(error: Exception): SyncProblem {
            val messages = generateSequence<Throwable>(error) { it.cause }
                .take(5).mapNotNull { it.message }.joinToString(" ")
            val operation = op.find(messages)?.value
            val http = status.find(messages)?.groupValues?.get(1)?.toIntOrNull()
            val writing = operation?.contains(Regex("PUT|POST|MKDIR|CreateBucket|DELETE|createUploadSession|multipart")) == true
            val missing = listOf("读取不到", "远端缺少", "网盘缺少", "缺失", "不完整", "无法解析")
                .any { it in messages }
            val invalid = error is SyncException.Integrity || missing || http == 404
            val incomplete = invalid && !writing && "本地" !in messages && "本机" !in messages &&
                "回滚" !in messages && "不支持" !in messages && error !is SyncException.Capability &&
                (http == null || http == 404)
            return SyncProblem(
                operation ?: when {
                    "附件" in messages -> "照片"
                    "索引引用的变更对象读取不到" in messages -> "索引中的日记缺失"
                    "索引" in messages && "变更对象" in messages -> "索引与日记不符"
                    "索引" in messages && "检查点" in messages -> "历史索引异常"
                    "索引缺失" in messages -> "索引缺失"
                    "索引提交后未确认" in messages -> "索引写入待确认"
                    "索引条件写" in messages -> "索引更新冲突"
                    "索引" in messages && "回滚" in messages -> "索引版本异常"
                    "索引" in messages && "解压" in messages -> "索引解压失败"
                    "索引" in messages -> "索引"
                    "元数据" in messages -> "空间信息"
                    "变更" in messages -> "日记"
                    else -> "数据校验"
                }, http, incomplete, error is SyncException.Transient || http == 404
            )
        }
    }
}
