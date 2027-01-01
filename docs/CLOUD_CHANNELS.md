# 云盘渠道可行性（OneDrive / Google Drive / Dropbox / 百度 / 115）

> 状态：**研究记录，未实现任何云盘适配器**。结论先行：OneDrive、
> Google Drive、Dropbox 都有官方公开 API 与应用专属目录权限，
> 技术上可行，但都要过厂商应用注册/审核，且条件写入语义须逐家
> 实测后才能决定多设备同步是否成立；百度网盘有官方开放平台但
> 准入与配额是主要风险；115 开放平台曾暂停服务，现阶段不做。
> 任何一家都不逆向私人接口、不抓包复用客户端凭据。
>
> 数据来源与时效：下表数字为 2026-12-31 联网核查的公开资料，
> 厂商政策随时变，立项时须复核官方文档原文。标注「二手来源」的
> 数字未经官方原文确认，不得据此承诺。

## 1. 总表

| 渠道 | 官方 API | 最小权限形态 | 应用审核 | 配额/限流（核查值） | 条件写 | 结论 |
|---|---|---|---|---|---|---|
| OneDrive | Microsoft Graph | `Files.ReadWrite.AppFolder` 应用专属目录 | Entra 应用注册；个人账号可自助同意 | 容量计入用户 OneDrive 配额；Graph 限流 429 + Retry-After，无公开固定数值 | ETag/If-Match 支持情况待实测 | 可行，第二梯队首选候选 |
| Google Drive | Drive API v3 | `drive.appdata`（隐藏应用数据）或 `drive.file` | OAuth 同意屏；非敏感 scope 审核较轻 | 100 万配额单位/分钟/项目、32.5 万/分钟/用户（2026-05 新模型） | 待实测 | 可行；appDataFolder 对用户不可见需权衡 |
| Dropbox | API v2 | App folder 访问类型 + `files.content.write` 等 scope | App Console 注册；生产用户数超限需审核 | 限流数值不公开，429 + Retry-After；单请求上传上限 150 MB | 待实测（rev 机制） | 可行；限流不透明是风险 |
| 百度网盘 | 开放平台 API | OAuth `basic,netdisk` | 开发者入驻 + 应用上线审核 | 二手来源称未过审应用限 10 用户/10 次每小时，**未经官方核实** | 未知 | 高风险，先做准入验证再谈开发 |
| 115 | 开放平台 API | 开发者认证（个人需身份证件） | 入驻审核 | 未核实 | 未知 | 平台曾于 2026-08 暂停 API 服务，现阶段不做 |

## 2. OneDrive（Microsoft Graph）

- 应用专属目录：`Files.ReadWrite.AppFolder` scope 把访问限制在
  单个应用文件夹（`/me/drive/special/approot`），是最小权限形态；
  文件夹容量计入用户 OneDrive 配额。来源：
  https://learn.microsoft.com/en-us/graph/onedrive-sharepoint-appfolder
- 注意该权限在 OneDrive 权限参考中标注为 preview 且委托权限仅
  个人账号有效，工作/学校账号路径不同，立项时须确认目标用户群。
  来源：https://learn.microsoft.com/en-us/onedrive/developer/rest-api/concepts/permissions_reference?view=odsp-graph-online
- 上传：小文件直传、大文件 createUploadSession 分片续传；
  限流以 429 + Retry-After 表达，官方不承诺固定速率，
  引擎退避策略须适配。
- 待实测：If-Match/ETag 条件写是否真原子、列举一致性、
  delta 查询游标稳定性、删除语义（回收站保留期）。

## 3. Google Drive（Drive API v3）

- 权限形态二选一：`drive.appdata`（appDataFolder 隐藏目录，
  用户在 Drive 界面看不见、卸载应用即删）或 `drive.file`
  （仅应用创建/用户打开的文件，可见）。两者均为非敏感 scope，
  OAuth 审核负担小于全盘 `drive` scope（受限 scope，需严格审核）。
  日记同步数据对用户不可见是双刃：防误删，但用户无法自查/迁移，
  界面须讲清；倾向 `drive.file` + 应用专属文件夹。
- 配额（2026-05-01 起新项目模型，二手汇总自官方文档）：
  每项目 1,000,000 配额单位/分钟、每用户 325,000/分钟；
  操作计价如 list 100 单位、下载 200 单位、创建/更新 50 单位。
  个人日记量级远够用，但首次全量同步的 list/download 计价要算。
  来源：https://github.com/james2256/omnidrive/blob/HEAD/docs/google-drive-api.md
- 待实测：条件写（If-Match 与文件 version/md5Checksum 语义）、
  changes 游标、appDataFolder 的列举分页、配额错误形态。

## 4. Dropbox（API v2）

- App folder 访问类型把应用限制在专属文件夹；scope 如
  `files.content.write`、`files.metadata.read`。OAuth 2.0 +
  PKCE，离线刷新令牌。单请求 `/files/upload` 上限 150 MB，
  大文件走 upload session 分片。
- 限流：官方明确不公布确切数值，按授权维度限流，429 +
  Retry-After；并发写同一命名空间可能触发
  `too_many_write_operations`。来源：
  https://docs.dropboxapi.com/dropbox-api/docs/performance
- 待实测：文件 rev 是否可作条件写前置（update 模式带 rev）、
  list_folder 游标与 longpoll、删除/版本保留语义。
- 风险：限流不透明意味着首次大同步的退避只能靠实测调参；
  应用从开发状态转生产（用户数超阈值）需 Dropbox 审核。

## 5. 百度网盘

- 有官方开放平台与 OAuth 2.0 API（文件列表、上传 precreate/
  分片/create、下载 dlink 等），个人开发者可注册应用。
- 主要风险是准入与配额：二手来源称应用未通过「公开发布」上线
  审核时配额极低（10 个用户、每小时 10 次），且使用规范对
  网盘迁移类工具有限制——**此数字未经官方原文核实**，但方向上
  说明：先做准入可行性验证（注册、提交审核、确认配额与用途
  合规），通过前不写适配器、不预留界面入口。
  来源（二手）：https://www.idealoop.top/idea/1498
- 上传分片固定 4 MB 且预上传须提交完整分片 MD5 列表（二手来源），
  对大附件与流式加密不友好，立项时须实测确认。
- 结论：第三梯队维持。准入验证不过，结论就是不支持，
  不转逆向私人接口（BaiduPCS 等非官方路径一律不用）。

## 6. 115

- 有官方开放平台（open.115.com），开发者入驻需认证，
  个人开发者须提交身份证件等资料；开放接口含文件上传/下载/
  分享/移动/删除。来源：https://open.115.com/
- 二手来源称 115 于 2026-08-08 宣布暂停 API 开放平台服务、
  恢复时间待定（官方客户端不受影响）。来源（二手）：
  https://post.smzdm.com/p/ad72zzwp/
- 结论：平台稳定性未明 + 个人开发者实名门槛，现阶段不做；
  待平台恢复并有明确配额/条款后再复评。Cookie 挂载等非官方
  路径一律不用。

## 7. 通用门禁（任一云盘立项前）

1. 官方文档复核：权限、配额、审核、条款（是否允许同步类用途、
   数据存放地域、用户数据处理要求）。
2. 能力实测：条件写原子性、列举一致性、Range、删除语义、
   限流错误形态，用真实账号跑 probeCapabilities + 契约套件，
   结果记入 COMPATIBILITY_MATRIX.md。
3. 最小权限：只申请应用专属目录级权限；凭据只存 Keystore
   包装存储；令牌刷新与撤销流程完整。
4. 顺序：第一梯队（自建/S3/WebDAV）真实验证与安全审查通过后，
   才逐个启动云盘；一家被拒或政策变化不影响已开放渠道与本地数据。
