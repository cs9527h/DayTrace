# 拾光日记数据格式 v1

所有导出都是明文。图片可能带有位置、设备等 EXIF 信息。应用锁不保护已导出的文件。请只向自己信任的存储位置导出。

## 完整 ZIP

完整恢复与合并走此格式（设置「导入 → 拾光日记备份」）。使用常规 ZIP、无注释，按以下顺序写入。文件名使用 UTF-8，不使用绝对路径、目录项、ZIP64 或多卷压缩。

1. `manifest.json` 包含整数 `version`（1）及字符串 `journal.json`（后一个文件原始字节的 SHA-256，小写十六进制）。
2. `journal.json` 包含整数 `version`（1），数组 `entries`、可选对象 `draft`、对象 `media` 与 `appearance`。没有草稿时省略该键。
3. 每个图片文件命名为 `images/<uuid>`，内容是应用持有的原始文件（选择节省空间导入时为压缩后的 JPEG）。`media` 是图片 UUID 到 SHA-256 字符串的映射。清单必须恰好覆盖所有日记、回收站和草稿所引用的图片。不同记录可以共享同一个图片。顺序由每条记录里的 `photos` 数组决定。

例如，单条记录可以表示为

```json
{
  "id": "902d8b9b-521f-45b7-8237-874322a791aa",
  "time": 1709164800000,
  "zone": "Asia/Shanghai",
  "text": "二月的最后一天。\n阳台的花开了。",
  "photos": [],
  "tags": "花,春天",
  "mood": "开心",
  "weather": "晴",
  "favorite": true,
  "deleted": false
}
```

`id` 和所有图片标识为小写 UUID。时间是 Unix 毫秒，`zone` 是记录时的 Java ZoneId，用于恢复当地日期。标签、心情、天气、正文用字符串原样保存。布尔值为 JSON 布尔值。草稿使用相同结构，编辑中的草稿可以和已保存记录共用 ID。归档包含回收站，导入后保留删除标记。

`appearance` 仅包括 dark（整数，0 跟随系统、1 浅色、2 深色）、scale（字号倍数）、calendar（默认打开月历）、compact（压缩后续图片）、language（语言）。不包括应用锁、权限、凭据或自动备份策略。完整性摘要用于识别损坏，无法证明文件来源，恶意修改者可以重新计算摘要。

## 其他明文导出

- JSON 使用上述日记对象结构，仅含未删除记录和对应图片摘要，不含图片本体。
- Markdown 和 HTML 包含时间、可选信息、转义后的正文以及内嵌图片数据。Markdown 使用内联 HTML，禁用内联 HTML 的阅读器可能无法显示图片。阅读器还需支持相应图片编码。
- CSV 使用 UTF-8 和 CRLF，列为 id、time、zone、text、tags、mood、weather、favorite、photos。时间为 ISO 8601 带时差时间，图片 UUID 以空格分隔。引号按 CSV 规则加倍，潜在公式字段前加单引号。跨表格软件打开时仍建议按文本导入。

后三类阅读导出均不包含草稿与回收站，不应代替 ZIP。

## 通用导入

设置「导入 → 导入日记」自动识别以下格式，统一先预览计数（日记/照片/已有/内容不同/跳过/缺失照片），确认后先自动备份当前库到应用私有目录（保留最近 5 份），再同事务合并。条目 ID 由源 ID 或内容指纹确定性派生：重复导入零新增，同 ID 内容不同保留本地不覆盖。源中标记已删除的记录导入回收站。无法识别的单条记录跳过并计数，不拖垮整批；结构整体不可识别时整包拒绝。

- Markdown：单文件或 ZIP 包（多篇 .md）。支持 frontmatter（id/date/title/tags/mood/weather/favorite/zone/images）、无 frontmatter 纯文本（日期取文件名中的 yyyy-MM-dd，否则取文件修改时间）、一篇多条 frontmatter 分段、拾光日记自家 Markdown 阅读副本（照片为内嵌数据，不恢复）。ZIP 包内相对路径图片引用随正文导入。
- JSON：条目数组，或含 entries/diaries/records/items/data 数组的对象，或单条对象。字段别名：text/content/body/note、time/date/created_at/timestamp 等（ISO 时间或 epoch 秒/毫秒）、id/uuid、tags（数组或字符串）、mood、weather、favorite/starred、zone/timezone。自家 JSON 导出的 UUID 沿用，往返幂等；其照片只有摘要无本体，不恢复。
- CSV：RFC 4180 引号规则，分隔符自动识别逗号/分号/制表符；需含日期列与正文列（中英文表头均可）。自家 CSV 导出可直接导回（公式防护前缀自动还原，照片列不恢复）。
- Day One JSON：单文件或 ZIP 包（Journal.json + photos/）。映射 uuid/creationDate/timeZone/text（去除 dayone-moment 图片占位）/tags/starred/weather.conditionsDescription/photos.identifier。
- Journey JSON：单文件或 ZIP 包（.json + 照片文件）。映射 id/date_journal/timezone/text（HTML 转纯文本）/tags/favourite/weather.description/photos 文件名。数字型 mood 编码映射未知，不导入。
- 旅人日记 lrrj v2 备份包：manifest.json + diaries/*.md + images/，只导入正文与照片（该格式无邮票/心情/天气/标签）。

Day One 与 Journey 的字段映射按其公开导出结构实现，尚未经脱敏真实样本验证，不宣称完全兼容；未知字段不猜测、不映射。单文件上限 128 MiB、ZIP 上限 2 GB、单次最多 50000 条；照片逐张校验可解码，包内缺失的照片计数提示、正文照常导入。

## 当前限制

v1 每条正文不超过 1 MiB UTF-8，标签、心情、天气各不超过 8192 字节，每条最多 256 张图片，单张输入不超过 64 MiB、边长不超过 32768、总像素不超过 1.28 亿。图片须能在导入设备上解码。原图模式保留字节，节省空间模式将方向应用到像素，最长边约 2048 像素以内并编码 JPEG，动画及透明度可能丢失。

ZIP 清单上限 4096 字节，journal.json 上限 16 MiB、50000 条记录、20000 个不同图片及 800000 个 JSON 节点。导出检查正文元数据与原图合计不超过 2,000,000,000 字节。导入还会限制输入 ZIP 大小和累计解压量。受可用内存与空间限制，接近上限时可能无法完成，尚未实现分卷。不要仅保留一份未经验证的归档。

## 本地数据库

`daytrace.db` 当前为 SQLite user_version 1。records 以记录 UUID 或特殊槽位 draft 为键，links 将记录与有序图片关联到 media。外键阻止保存不存在的图片引用。文件只在数据库提交删除最后一个引用后清理。写入时先将校验过的私有文件放到持久目录，再提交记录，进程重启时只清理数据库已登记且没有引用的附件和带有未完成写入标记的未引用文件。即使数据库丢失，也保留未知来源的旧原图。重新导入相同标识时需先比对原图摘要。缩略图属于派生文件，不进入 ZIP。

当前是初始版本，没有真实历史版本可供迁移。未知升级、降级均报错。以后必须加逐版本迁移、旧库夹具与迁移前后数据比对，不允许删库重建。
