# 网盘同步验收边界 · 0.2.0 (11)

| 渠道 | 业务写入 | 证据及限制 |
| --- | --- | --- |
| OneDrive | 实验，需应用目录权限及本轮探测通过 | 模拟 Graph 传输层。实际微软账号尚未验收。 |
| S3 | 实验，需条件创建、更新和列举实测通过 | CI 使用临时 S3 兼容存储和 path-style。未验证 AWS、R2、OSS 或具体用户的存储策略。 |
| WebDAV | 仅测试连接，不能新建或加入 | Apache mod_dav 的协议测试不证明原子条件更新。禁止单写者降级。 |

## OneDrive 复测

1. 用合成数据和独立的测试账号，在设备上登录。采用授权码、PKCE 和 state，只请求 Files.ReadWrite.AppFolder、offline_access。确认系统回调交给候选包。不要共享凭据、授权回调、预授权下载地址或恢复密钥。
2. 连接测试通过 GET /me/drive/special/approot 解析应用目录 ID。前缀保持 daytrace/v1。每级先查目录，缺失时 POST /me/drive/items/{parent-id}/children。请求为 JSON，包含 name、folder 空对象及冲突策略 fail。仅在 invalidRequest 且重新查询仍不存在时，重试省略策略的请求。禁止跟随改名、同名文件或远程快捷方式。
3. 用全新前缀测试逐级创建，用同一前缀复测复用。检查没有重复目录及遗留探针文件。若失败仅记录操作名、层级、HTTP 状态、错误码、账号类型与版本。目录可用不等于通过条件写探测。
4. 两台独立设备创建、恢复加入、离线编辑和合并，再核验图片哈希、邮票和删除恢复。测试结束后手动在微软账号中撤销测试授权。

[应用目录](https://learn.microsoft.com/graph/onedrive-sharepoint-appfolder) · [创建子目录](https://learn.microsoft.com/graph/api/driveitem-post-children?view=graph-rest-1.0) · [路径寻址](https://learn.microsoft.com/graph/onedrive-addressing-driveitems)

## 证据分层

- sync-real-services.yml 跑 S3 和 Apache 协议，能力不支持项单列。Silo 是 MinIO 系兼容实现。上游 MinIO 另设任务。
- paired.yml 启动 API 26、36 两个 AVD，分别通过 adb reverse 连接临时存储。先跑三个独立副本，再跑持久化 Store、恢复密钥、合成图片、冲突、轮换与撤销。结果以具体工作流、逐步哈希和阶段日志为准。
- 共享存储凭据必须单独撤销。设备登记依赖已持有的数据密钥，不能防止仍持有该密钥和网盘权限的成员冒充合法客户端。历史密钥与旧副本无法远程销毁。客户端加密尚未经独立安全审查。
- 旧渠道升级和导出路径见[退出与数据迁移](SYNC_ARCHITECTURE.md)。数据库和普通备份未额外加密。
