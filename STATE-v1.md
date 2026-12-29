# 02 本地状态、旧配置转换与恢复

本包供 03–08 使用。仅在临时目录和断网测试容器中验证。部署前还需要后续预览、投递、上传、清理及迁移验收。

## 数据所有权

配置根目录取 `CONFIG`，容器通常是 `/config`。仅支持一个应用进程写同一目录。两个 JSON 的 `schemaVersion` 与 SQLite 的 `PRAGMA user_version` 当前均为 1。应用版本号与格式版本相互独立。导入时生成新 `batchId`，写到两个 JSON 根对象和 `state.db.metadata`。缺少版本的旧格式要求全局对象、订阅数组、无任务库。已带版本的 JSON 缺库、混合批次、遇到不支持的版本均停止转换。

- `config.v2.json` 保存全局设置。磁盘上只存 `uploadSettings`、`messageSettings` 两个数组，旧 API 的 `notificationConfigList` 在加载时组装。保留模板、重试、排序、路径、映射、凭据、事件和高级设置。废弃通知渠道与 Bangumi 账户密钥不写入新 JSON。原始副本仍含敏感字段。
- `ani.v2.json` 的 `subscriptions` 保存订阅，`retiredIds` 保留已删订阅的 ID，允许历史记录继续引用。主源和备源分别持有 `sourceId`。缺失时根据订阅 ID、来源角色和备源 URL 生成，再随对象保存。备源重排保持 ID。相同 URL 的多个无 ID 备源需要先区分身份。
- `notDownload` 继续按旧命名号解释，`torrentBans` 存储小写 hash 和别名。两个范围共用 `ruleRevision`。页面提交需带当前 `formBatch` 和修订号。规则变化递增修订，旧页面被拒绝。同名替换沿用原订阅 ID 和禁令。规则只有 JSON 一份。清缓存与任务重放不修改禁令。
- 每条订阅的 `upload` 和 `message` 独立。显式 false 保持关闭，缺失沿用旧默认并记录差异。多个同类启用渠道拒绝切换，保留停用条目。非 qBittorrent 下载器暂停自动投递。旧 `database.db` 仍是重命名缓存。

### 脱敏片段

旧全局设置和订阅的相关字段如下，省略无关项。

```json
{"notificationConfigList":[
  {"notificationType":"OPEN_LIST_UPLOAD","enable":true,"openListUploadHost":"http://fixture.invalid","openListUploadApiKey":"<脱敏>","openListUploadPath":"/dest","openListUploadLocalPathPrefix":"/downloads","openListUploadLocalOpenListPathPrefix":"/local","retry":7,"statusList":["DOWNLOAD_END"]},
  {"notificationType":"SERVER_CHAN","enable":true,"serverChanType":"SERVER_CHAN_3","serverChanSendKey":"<脱敏>","statusList":["ERROR","OMIT"]}
]}
```

```json
[{"id":"sample-series","title":"Orbit","season":2,"url":"http://fixture.invalid/rss/main","offset":-27,"notDownload":[1],"upload":false,"message":false}]
```

转换后的两个文件保留这些字段。示例中的批次、来源 ID 已缩写。

```json
{"schemaVersion":1,"batchId":"<批次>",
 "uploadSettings":[{"notificationType":"OPEN_LIST_UPLOAD","enable":true,"openListUploadHost":"http://fixture.invalid","openListUploadApiKey":"<脱敏>","openListUploadPath":"/dest","openListUploadLocalPathPrefix":"/downloads","openListUploadLocalOpenListPathPrefix":"/local","retry":7,"statusList":["DOWNLOAD_END"]}],
 "messageSettings":[{"notificationType":"SERVER_CHAN","enable":true,"serverChanType":"SERVER_CHAN_3","serverChanSendKey":"<脱敏>","statusList":["ERROR","OMIT"]}]}
```

```json
{"schemaVersion":1,"batchId":"<批次>","retiredIds":[],"subscriptions":[
  {"id":"sample-series","sourceId":"<主源>","title":"Orbit","season":2,"url":"http://fixture.invalid/rss/main","offset":-27,"offsetScope":"BOTH","notDownload":[1],"torrentBans":[],"ruleRevision":0,"upload":false,"message":false}
]}
```

## 状态库与调用契约

[StateStore.java](ani-rss-application/src/main/java/ani/rss/state/StateStore.java) 包含建表语句和事务接口。时间字段使用 Unix 毫秒，事件 ID 由调用方根据稳定业务身份生成，重试沿用原 ID。

| 表 | 身份与约束 | 含义 |
| --- | --- | --- |
| episode | 订阅、季、类型、逻辑号唯一 | 逻辑号用规范十进制文本，12.50 与 12.5 相同，12 独立 |
| candidate、alias | 集、来源、条目身份、原号、偏移、范围唯一，别名按候选去重 | 同 hash 可分属多源。源号 n，偏移 d。BOTH 的标记号和命名号均为 n+d。RENAME 仅命名加 d。EPISODE 仅标记加 d。逻辑号独立传入 |
| work | kind 与 event_id 唯一 | DOWNLOAD、COPY、MESSAGE、CLEANUP 各自拥有状态。相同集与版本只允许一个活跃下载，UNKNOWN 也占位。相同文件各有至多一个复制与清理任务 |
| media_file | 下载 ID、相对路径唯一 | 区分视频、字幕，保存大小、文件身份、校验值、源路径。通过下载关联版本与 qB hash。文件身份变化拒绝悄悄覆盖 |
| history | kind 与 location 唯一 | 旧标记、种子或链接缓存和运行时观察到的 qB 完成标签只有 UNCONFIRMED。导入期间不查询 qB |
| audit | 任务 ID 关联状态变化 | 保留时间与核对证据。work 另有错误类别、尝试次数、下次执行时间、暂停前状态和暂停归属字段 |

1. `enqueue` 重放同事件返回原任务，沿用首次目标路径，不覆盖回执。到期 READY 才能进入 CLAIMED，领取时生成独立令牌，记录起始、租约和尝试次数。未写意图可 `release` 延后或 `cancelReady` 取消。过期 CLAIMED 回到 READY。
2. 外部调用前用有效令牌写 INTENT。超时不明或意图过期进入 UNKNOWN，禁止自动重发。先核对本地证据与 qB 或复制 ID，再用 `reconcile` 记录外部 ID 和证据。接单后为 ACCEPTED，不能再次领取。
3. 同步回执用 `complete`，已接单的异步回执用 `completeAccepted` 核对外部 ID。SUCCEEDED 必须有回执和时间。CANCELLED 和 SUCCEEDED 不再活跃。复制要提供保留到期时间，才能在到期后领取同文件同版本的清理任务。领取资格本身不授权删除，执行前仍须复核文件身份、相关附件及做种状态。
4. 当前 RSS 提交用源号加该来源偏移作为季内逻辑号，使用 default 版本。03–04 还需处理映射冲突、无可靠 hash 的合并、所有入口的并发禁下和接单后写标记。05–06 接入逐文件复制与消息执行器、可靠回执、做种恢复和清理。旧时间扫描、通知后删除、按标记数量判完结均已停用。07–08 接入按源重试、逐集缺口与完结判定。

## 快照和故障恢复

启动在调度前恢复 `.switch`，校验 JSON、库版本、表结构、完整性和引用。旧格式先在 `.batches/<操作 UUID>/new` 缓存转换结果。转换差异写入 `report.txt`。启动升级仅切换两个 JSON 和新库，原目录树原地保留。导入 ZIP 按整批替换，缺失的旧目录恢复为空，绝不继承现有库。新 ZIP 以 `manifest.json` 记录所有数据文件的 SHA-256，旧 ZIP 检查路径、清单范围、长度和 CRC。校验和用于发现损坏，请只恢复可信来源的备份。

- 导出与定时备份使用同一快照入口，在写入锁内用 SQLite `VACUUM INTO` 生成独立副本，包含已提交的 WAL 内容。范围为两个 JSON、state.db、可选 database.db、torrents、files、img。定时任务先写临时文件，成功后改名再清理过期 ZIP。
- 导入校验完成后排空请求、调度线程与已排队异步操作，关闭旧重命名缓存连接。先持久化切换清单和日志，再逐项把原数据改名到 `before/`，最后重新加载并提交。保留成功导入的原 ZIP、切换前副本和报告。目录含凭据，应限制访问并按可用空间管理，不纳入自动导出的 ZIP。
- 切换失败会回滚后按原运行状态恢复调度。若进程中途退出，保留整个配置目录，先停写并另做副本，修复磁盘空间或权限，再用同版本启动。存在 `.switch` 时依 `plan` 回滚，已提交批次直接校验。不要单删日志、WAL、某个 JSON 或 state.db。
- 遇到更高版本或引用损坏，请使用兼容程序，或停写后在隔离目录恢复最近通过验证的整批备份。需回到旧版时取对应 `before/` 的全部已替换成员，并保留同一时点未切换的目录。旧程序不能直接读取新版订阅对象。

## 回归入口

在仓库根目录执行 `./docker/test-baseline.sh`。依赖与隔离方式见 [01 基线](BASELINE-v1.8.md)。[状态测试](ani-rss-application/src/test/java/ani/rss/state/) 覆盖领取、重放、偏移、独立回执、过期意图、保留期、切换中断、重载失败、损坏 ZIP、未知版本与 WAL 并发导出。[接口测试](ani-rss-application/src/test/java/ani/rss/baseline/ImportTests.java) 覆盖旧 ZIP 连续导入、过期表单和定时备份回读。断电通过构造中途切换的文件系统状态模拟，空间不足通过暂存阶段注入 I/O 异常模拟。

2026-12-29 断网回归共 23 项通过，含原有 10 项和新增 13 项。连续导入 v18 ZIP 后仍为 3 条订阅、2 个旧标记、1 份种子、0 个任务。导入接口用例的模拟服务请求为 0。已验证清单正确但库损坏、引用悬空、版本过高均在暂停调度前被拒绝。并发导出的两份 WAL 快照均独立通过启动校验。
