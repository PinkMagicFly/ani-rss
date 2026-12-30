# 02–09 本地状态、投递恢复与逐集追更

本页记录 02 的存储格式、04 的禁下与投递约定，05 的上传和消息处理，06 的重启恢复与安全清理，以及 07、08 的调度和补集。09 的接口变化和字段兼容详见 [后端交接](BACKEND-09.md)。仅在临时目录和隔离环境中验证。

## 11 主动删除与中断恢复

日常暂停请使用停订。单删和批删都先调用 `POST /api/previewDeletion`，请求为订阅 ID 数组。核对任务数、文件数、估算空间、没有回执的登记文件数、受保护样本及冲突。大小按逻辑字节数估算，稀疏文件、硬链接和备份重打包可能改变实际释放量。取消不会改动订阅、任务和媒体。旧客户端需要刷新。

确认后向 `POST /api/deleteAni?deleteFiles=true` 提交相同 ID 数组，`X-Confirm-Deletion` 带预览返回的 confirmation。服务器重新核对批次、订阅版本、下载器、清单及文件身份。共享 hash 必须同时选中其全部所有者，多个目标作为同一组续办。共享封面保留。所有专属媒体都会移除，包括未下完、未上传、做种和人工保留项。网盘保持原状。自动清理仍要求上传成功凭据、保留期和逐文件检查。

- `DONE` 表示该组的应用侧核对通过。独立回退包、迁移副本、容器与宿主日志须由维护人员单独复核。SQLite 启用 secure_delete，核对外键和完整性并请求截断 WAL。这些步骤无法证明存储介质或独立快照已物理擦除。
- `BLOCKED` 时核对冲突再预览。在途复制由原工作线程按原任务 ID 有限跟踪。结果未知、无有效 qB 清单、缓存证据矛盾、越界链接、文件更换或旧目录已超出许可范围时先人工核对。禁止通过改库伪造回执。未登记的同目录文件不按前缀认领。
- `RETRY` 时保留配置根下的 `.delete-pending.json`，禁止目标调度和整批导入、导出。使用列表上方的续办入口，或读取 `POST /api/pendingDeletion`，携带返回的同组 ids、confirmation 及 `resume=true` 重试。先检查 qB 状态、文件身份、剩余磁盘、备份完整性及访问权限。勿删除待办或用旧批次覆盖。NORMAL 重启在调度前尝试续办，其他恢复模式只冻结。阶段依次为 QB、FILES、COPIES、STATE、JSON。请求超时先读待办，已移除的任务不会重新投递。
- 仍使用 schemaVersion 1 与 user_version 1。旧版 retiredIds 只是待核对记录，保留其历史引用以读取 v1.9、v1.10。启动不据此删除媒体或 qB 任务。确认后只清理有证据的专属记录。没有可靠来源的旧下载需要人工核对。普通保存拒绝缺失条目。新增订阅由服务端分配新 ID，编辑和同名替换保持原有身份。任务重试需带 X-Subscription-Id 和任务 ID。
- 应用管理的 backup ZIP、已导入 ZIP 与切换前副本会随确认清理。ZIP 在独立目录重建、重新展开并复核。故障后保留原始目录排查。恢复独立历史备份前，按归档清单核对时间点、任务和媒体归属，旧快照可能复活已删内容。先隔离恢复，确认该时间点适用再决定是否切换。不得用旧版回退样本重建已删订阅。

## 数据所有权

配置根目录取 `CONFIG`，容器通常是 `/config`。仅支持一个应用进程写同一目录。两个 JSON 的 `schemaVersion` 与 SQLite 的 `PRAGMA user_version` 当前均为 1。应用版本号与格式版本相互独立。导入时生成新 `batchId`，写到两个 JSON 根对象和 `state.db.metadata`。缺少版本的旧格式要求全局对象、订阅数组、无任务库。已带版本的 JSON 缺库、混合批次、遇到不支持的版本均停止转换。

- `config.v2.json` 保存全局设置。磁盘和 API 都使用 `uploadSettings`、`messageSettings` 两个数组。`notificationConfigList` 仅用于旧格式导入。保留模板、重试、排序、路径、映射、凭据、事件和高级设置。废弃通知渠道与 Bangumi 账户密钥不写入新 JSON。原始副本仍含敏感字段。
- `ani.v2.json` 的 `subscriptions` 保存订阅，`retiredIds` 仅兼容旧版退役记录，新删除不写入退役 ID。主源和备源分别持有 `sourceId`。缺失时根据订阅 ID、来源角色和备源 URL 生成，再随对象保存。备源重排保持 ID。相同 URL 的多个无 ID 备源需要先区分身份。
- `notDownload` 继续按旧命名号解释，`legacyOffsets` 记录旧命名号到逻辑号的可能偏移。`episodeBans` 保存新禁用的逻辑集号，`torrentBans` 存储小写 hash 和别名。两个范围共用 `ruleRevision`。页面提交需带当前 `formBatch` 和修订号。规则变化递增修订，旧页面被拒绝。同名替换沿用原订阅 ID 和禁令。规则只有 JSON 一份。清缓存与任务重放不修改禁令。
- 每条订阅的 `upload` 和 `message` 独立。显式 false 保持关闭，旧格式缺失时关闭并记录差异。多个同类启用渠道拒绝切换，保留停用条目。非 qBittorrent 下载器暂停自动投递。旧 `database.db` 仍是重命名缓存。

### 脱敏片段

旧全局设置和订阅的相关字段如下，省略无关项。

```json
{"notificationConfigList":[
  {"notificationType":"OPEN_LIST_UPLOAD","enable":true,"openListUploadHost":"http://fixture.invalid","openListUploadApiKey":"<脱敏>","openListUploadPath":"/dest","openListUploadLocalPathPrefix":"/downloads","openListUploadLocalOpenListPathPrefix":"/local","retry":7,"statusList":["DOWNLOAD_END"]},
  {"notificationType":"SERVER_CHAN","enable":true,"serverChanType":"SERVER_CHAN_3","serverChan3ApiUrl":"<脱敏>","statusList":["ERROR","OMIT"]}
]}
```

```json
[{"id":"sample-series","title":"Orbit","season":2,"url":"http://fixture.invalid/rss/main","offset":-27,"notDownload":[1],"upload":false,"message":false}]
```

转换后的两个文件保留这些字段。示例中的批次、来源 ID 已缩写。

```json
{"schemaVersion":1,"batchId":"<批次>",
 "uploadSettings":[{"notificationType":"OPEN_LIST_UPLOAD","enable":true,"openListUploadHost":"http://fixture.invalid","openListUploadApiKey":"<脱敏>","openListUploadPath":"/dest","openListUploadLocalPathPrefix":"/downloads","openListUploadLocalOpenListPathPrefix":"/local","retry":7,"openListUploadNoOverwriteConfirmed":false}],
 "messageSettings":[{"notificationType":"SERVER_CHAN","enable":true,"serverChanType":"SERVER_CHAN_3","serverChan3ApiUrl":"<脱敏>","statusList":["ERROR","OMIT"]}]}
```

```json
{"schemaVersion":1,"batchId":"<批次>","retiredIds":[],"subscriptions":[
  {"id":"sample-series","sourceId":"<主源>","title":"Orbit","season":2,"url":"http://fixture.invalid/rss/main","offset":-27,"offsetScope":"BOTH","notDownload":[1],"legacyOffsets":[0],"episodeBans":[],"torrentBans":[],"ruleRevision":0,"upload":false,"message":false}
]}
```

## 状态库与调用契约

[StateStore.java](ani-rss-application/src/main/java/ani/rss/state/StateStore.java) 包含建表语句和事务接口。时间字段使用 Unix 毫秒，事件 ID 由调用方根据稳定业务身份生成，重试沿用原 ID。

| 表 | 身份与约束 | 含义 |
| --- | --- | --- |
| episode | 订阅、季、类型、逻辑号唯一 | 逻辑号用规范十进制文本，12.50 与 12.5 相同，12 独立 |
| candidate、alias | 集、来源、条目身份、原号、偏移、范围唯一，别名按候选去重 | 同 hash 可分属多源。源号 n，偏移 d。BOTH 的标记号和命名号均为 n+d。RENAME 仅命名加 d。EPISODE 仅标记加 d。逻辑号独立传入 |
| work | kind 与 event_id 唯一 | DOWNLOAD、COPY、MESSAGE、CLEANUP 各自拥有状态。相同集与版本只允许一个活跃下载，UNKNOWN 也占位。相同文件各有至多一个复制与清理任务 |
| delivery receipt | 与 COPY work 为同一行 | SUCCEEDED、receipt 和 succeeded_at 只在明确的 OpenList 成功终态与任务 ID、文件名、路径、字节数匹配后落盘。FAILED、取消、查询暂停和待确认均保留源文件 |
| MESSAGE work | kind/event_id 唯一 | 选中的 Server酱事件独立领取、重试与补发。缺集和摸鱼提醒在 REMINDER 类型的 episode 范围下用事件明细保存 24 小时去重集合，不创建伪造的下载或候选记录 |
| media_file | 下载 ID、相对路径唯一 | 区分视频、字幕，保存大小、文件身份、校验值、源路径。通过下载关联版本与 qB hash。文件身份变化拒绝悄悄覆盖 |
| history | kind 与 location 唯一 | 旧标记、种子或链接缓存和运行时观察到的 qB 完成标签只有 UNCONFIRMED。导入期间不查询 qB |
| audit | 任务 ID 关联状态变化 | 保留时间与核对证据。work 另有错误类别、尝试次数、下次执行时间、暂停前状态和暂停归属字段 |

1. `enqueue` 重放同事件返回原任务，沿用首次目标路径，不覆盖回执。到期 READY 才能进入 CLAIMED，领取时生成独立令牌，记录起始、租约和尝试次数。未写意图可 `release` 延后或 `cancelReady` 取消。过期 CLAIMED 回到 READY。
2. 外部调用前用有效令牌写 INTENT。超时不明或意图过期进入 UNKNOWN，禁止自动重发。先核对本地证据与 qB 或复制 ID，再用 `reconcile` 记录外部 ID 和证据。接单后为 ACCEPTED，不能再次领取。
3. 同步回执用 `complete`，已接单的异步回执用 `completeAccepted` 核对外部 ID。SUCCEEDED 必须有回执和时间。CANCELLED 和 SUCCEEDED 不再活跃。复制要提供保留到期时间，才能在到期后领取同文件同版本的清理任务。领取资格本身不授权删除，执行前仍须复核文件身份、相关附件及做种状态。
4. 当前 RSS 提交用源号加该来源偏移作为季内逻辑号，使用 default 版本。04 的规则和投递入口见下节。05 接入逐文件复制、按 ID 查询和独立消息执行器。明确失败保存为 UNKNOWN 和 `error_kind=COPY_FAILED`，任务列表和预览均显示 FAILED，禁止继续查询。用户取消保存为 CANCELLED。成功附件齐备后 retain_until 只设置一次。06 接管重启恢复、做种归属与安全清理。旧时间扫描、通知后删除、按标记数量判完结均已停用。

## 04 预览禁下与投递

既有订阅通过 `POST /api/downloadRules` 一次提交一批动作。前端以 `formBatch` 区分已保存订阅和已有 ID 的草稿。新草稿只随 `addAni` 保存。普通 `setAni` 不接受规则变更，版本过期时保留编辑内容并重取禁令。删除种子缓存和允许下载都不会触发投递。

```json
{"id":"sample-series","formBatch":"<当前批次>","ruleRevision":0,"changes":[
  {"scope":"TORRENT","action":"BAN","infoHash":"3fb6ba0cff9ed82a689347f8d604f6dc63434fb6","aliases":["https://fixture.invalid/main/a.torrent"]},
  {"scope":"EPISODE","action":"ALLOW","logicalEpisode":1,"episode":1}
]}
```

- 返回最终规则、`ruleRevision`、`submitted` 和 `conflict`。空操作列表可重读。重复请求已满足目标时不递增版本。过期且有任一变更时整批拒绝，前端用返回的规则刷新，等待用户重新选择。跨批次表单必须重新打开。
- 单种按订阅和 InfoHash 判定。支持十六进制、BTIH 磁链、可识别的种子 URL 和解析出的实际种子身份。缺少可靠 hash 时使用来源 ID 与 GUID 或链接生成的稳定标识，并保存链接别名。无歧义历史别名可用于预览。实际下载还会解析缓存或临时种子，身份冲突时暂停，解析命中临时禁令时合并身份并更新修订号。无 hash 的禁令未查明前，其余无法排除的候选也要等待。
- 整集按源号加来源偏移计算，12.5 与 12 分开。旧 `notDownload` 同时保留原命名号和对应逻辑号。旧 EPISODE 范围遇到多种可能偏移会保留原规则并提示核对。允许整集只清相应整集限制，允许种子只清单种限制。

### 07、08、10 的调用约定

| 入口 | 判定和结果 |
| --- | --- |
| `addAni` 首次检查、`refreshAni`、`refreshAll`、定时和间隔 | 汇入 `DownloadService.downloadAni → planRound → deliver`，在偏好排序前筛选主备候选。备源仍需启用并通过订阅规则 |
| 历史缓存、新种子、重试和 08 补集 | 用 `TorrentUtil.saveTorrent` 解析实物并复查，返回空则停止。经 `DownloadService.download` 进入 qB 适配器，禁止自行拼接添加请求或单独领取后发送 |
| qB 适配器 | `DownloadJournal.begin` 复查后领取，查 qB，再由 `send` 在订阅写锁内复查、写 INTENT 并发送一次。确认轮询在锁外。当前沿用全局订阅写锁，添加请求等待响应时其他订阅的规则写入也会等待 |
| `startCollection` | 解析原种子，核对 hash、历史归属、订阅 ID、标题和季、番剧链接及下载位置。有关联的整集限制同时检查合集映射和订阅偏移。归属冲突、无法排除受禁文件时停止。关联任务使用 COLLECTION 集类型，独立合集以 history 中的 COLLECTION_INTENT 防止未知结果重发 |

`DownloadJournal.latest` 返回 ALLOW、EPISODE_BANNED、TORRENT_BANNED、IDENTITY_UNKNOWN、STALE 或 DISABLED。只有 ALLOW 可以实际提交。暂无法识别的候选可先解析元数据。规则变更令该订阅旧 DOWNLOAD 队列的 READY 和 CLAIMED 失效，后续允许的候选由正常调度重新选择。写盘失败保留原规则，已失效的未发任务也需重新选择。

10 展示 INTENT 和 UNKNOWN 为「提交待确认」，ACCEPTED 为「已提交」。未知结果占位防重，后续 RSS 检查按 qB hash 与目标路径核对。明确拒绝记录为 CANCELLED，不推进进度。只有确认接单后才写 TV 集标记，缓存和标记都不能当作上传成功。禁令操作不撤回 qB 任务，也不删文件。

回归入口为 `./docker/test-baseline.sh` 和 UI 目录的 `node --experimental-vm-modules test/preview.test.js`。模拟 qB 在领取后、响应核对前分别等待。断言先禁用时 ADD 为 0，先发出时显示待确认或已提交且未删除。覆盖旧表单、草稿、部分冲突、重载、清缓存、拒绝和未知结果。07 的调度已接入上述入口，08 复用同一投递检查。

## 05 上传与消息独立投递

`DownloadCompletion` 从 qB 已完成清单登记本地文件身份、大小、视频或关联字幕、路径映射与当次目标。每个文件单独建立 COPY 行。来源路径、本机 OpenList 挂载和目标路径须为规范绝对路径，上传只提交 `POST /api/fs/copy` 的单个文件，明确关闭 overwrite、merge 和 skip-existing。客户端只接受唯一 ID，并校验服务端任务名和查询回执的 ID。成功还要求任务路径和总字节数与记录一致。成功后停止查询，不使用目录接口。无法确认身份、同名保护或回执关系时保留本地并待确认。

退避先按 10、30、60、120 秒，再每 120 秒查询。15 分钟无进度降至每 10 分钟，满一小时暂停。认证失败立即暂停，连续三次查询错误暂停。提交超时、缺失或多 ID 不能自动重发。明确返回 429 时按 2、10、30 分钟自动重试，最多三次。无法排除部分写入的终态失败交人工核对，用户取消不自动重试。手动继续查询沿用同一任务 ID。

消息独立选事件、持久去重和 retry 次数。下载开始、完成、缺集和摸鱼提醒进入 MESSAGE 队列。Server酱 HTTP 和 JSON 业务状态都要确认成功，消息失败只改变 MESSAGE 状态。下载页提供继续查询原 ID、重试满足安全条件的上传和单条补发。提醒不依赖可选下载行，按订阅、季和提醒事件保存 24 小时去重明细。

05 的后端测试使用脚本化回环服务并断外网。98 项通过，其中 [DeliveryTests](ani-rss-application/src/test/java/ani/rss/baseline/DeliveryTests.java) 的 59 项测试覆盖四种开关、状态枚举、超时、错配与重复 ID、取消、HTTP 401/404、附件部分失败、消息补发和重启中断。所有业务用例对 OpenList fs/list、fs/get、fs/remove 的调用为 0。实际 OpenList、Server酱、qBittorrent 和跨境链路留待 11B 验证。06 应复用此任务状态，不得用旧 qB 完成标签或消息结果推断复制回执。

### 06 的接入约定

- 仅配置回环地址。按 [OpenList v4.1.10 的复制处理](https://github.com/OpenListTeam/OpenList/blob/v4.1.10/server/handles/fsmanage.go) 提交。目标存在性检查可能遇到查询失败，不能单凭请求中的 `overwrite=false` 保证底层存储拒绝覆盖。旧配置默认未确认，核实目标存储策略后再勾选「同名保护」并保存。更换目标存储后需重新核实。未确认时只登记，保留原文件。
- `DeliveryJournal.take` 通过 token 互斥领取，到期的 ACCEPTED 仅查询原 external_id。按 [任务分组](https://github.com/OpenListTeam/OpenList/blob/v4.1.10/server/handles/task.go) 和 [tache 状态枚举](https://github.com/OpenListTeam/tache/blob/v0.2.2/state.go)，0、1、3、5、6、8、9 保持在途，2 成功，4 取消，7 失败。evidence 记录 origin、mapped、polls、errors、advancedAt、progress。attempts 统计领取提交次数，查询不增加此值，next_run 按毫秒保存下次时间。无有效 ID 的过期 INTENT 不能恢复为 READY。
- 成功回执通过 file_id 关联 media_file 和首次目标 target。每个下载的最后一份必需回执写入时，统一写入 retain_until，等于首次全部成功时间加两小时。06 会再次核对文件及做种状态。05 不执行暂停、恢复做种或删除文件。
- 下载页通过 `POST /api/deliveryTasks` 读取本地记录。`retryUpload` 按 hash 和可选 id 重试已确认可安全提交的文件。`continueUpload` 按 hash 和 id 恢复原复制任务查询。`resendMessage` 要求消息 id，无种子的提醒可省略 hash。服务端复核当前允许的 action。
- 模拟运行中、一次查询超时、成功、重复成功的序列，实际提交 1 次、查询 3 次、成功后查询 0 次，下载完成消息 1 次。Server酱仅能按本地已确认回执去重，服务端已接收但回复丢失时，重试仍可能重复通知。

## 06 启动恢复与安全清理

### 启动前选择运行模式

模式文件是配置根目录下的 `recovery.mode`。容器内一般为 `/config/recovery.mode`。在**首次启动前**向持久挂载的配置目录写入文件。下例中的 `CONFIG` 是操作机上的配置目录路径。演练使用副本，确保同一目录同时只有一个写入进程。

```sh
printf '%s\n' LOCAL > "${CONFIG:?请先指定配置目录}/recovery.mode"
```

启动先读取模式，再校验和转换本地配置。模式文件独立于 ZIP 和两个 JSON，进程重启后继续生效。空文件、符号链接、无法读取或拼写错误会阻止启动。**未设置文件时默认 NORMAL**，不要在切换过程中移走文件。旧版程序不识别此开关。

登录后可在启动日志中核对“运行模式”，或向应用发送以下请求。示例使用当前登录令牌，`BASE` 是应用地址。接口返回的 `data` 是本进程实际模式，修改文件要到下次启动才生效。

```sh
curl -fsS -X POST -H "Authorization: $TOKEN" "$BASE/api/recoveryMode"
```

| 模式 | 生效范围 |
|---|---|
| LOCAL | 只加载本地状态。允许登录、读取配置、订阅、投递任务、逐文件记录和待确认标签。自动任务全部暂停，手动刷新、导入、补发和清理也不可执行。受限接口返回 HTTP 503。 |
| DELIVERY | 核对 qB、补登记已完成文件并处理做种、复制与消息队列。不启动定时 RSS、重命名或删除。可产生真实外部写入，包括积压消息与未提交复制。 |
| MANUAL | 在 DELIVERY 基础上运行重命名，允许预览、手动刷新一条订阅及逐文件确认。单条刷新可能投递该订阅的多个候选。定时 RSS 和清理仍暂停。 |
| NORMAL | 恢复全部常规调度，清理线程在恢复完成后启动，到期文件可在首轮处理。 |

隔离演练保持 LOCAL。需要逐步恢复时，先核对配置、订阅开关、路径、积压任务和外部服务指向，确认允许写入。停应用，将上例中的 `LOCAL` 换成 `DELIVERY` 后重新写入并启动，检查队列和做种归属。再按同样步骤切至 `MANUAL` 验证单条订阅。最后核对清理开关和到期清单，显式写入 `NORMAL` 并重启。每次启动后重新查询模式。需要冻结时停应用、写回 LOCAL 并重启。模式切换不会撤销已经发出的外部请求。

### 中断处理

- 进程启动及隔离导入时收回上一代租约。尚未写入请求意图的工作重新排队，保留原退避时间。qB 添加结果未知时只按 hash 和保存目录核对，无法证明接单时继续占位。已接单的下载按本次 qB 完成清单、文件名和登记路径生成文件、复制和消息任务，同一事务写回。旧完成标签单独留作待确认。
- 复制已发但缺 ID 时保留源文件，需到网页核对。已受理任务只查询原 ID，沿用计数和时间。暂停查询的任务等用户操作。成功任务只补齐保留期、清理记录和独立消息，不再提交或查询复制。消息发送中断且结果不明时由用户核对后补发。
- 暂停前在 DOWNLOAD 的 `previous_seeding_state` 和 `pause_owner` 记录原状态、随机归属标签、qB 创建时间、原因和关联数，hash 与目录沿用下载记录。仅暂停当前在做种的关联项。已确认暂停才进入 OWNED。按关联 COPY 行重算占用数，最后一个结束或满一小时恢复。每分钟及重启时复核。已手动暂停、标签缺失、任务被替换、状态改变或操作结果不明时不自动启动。REVIEW 需人工处理。
- 要在程序暂停期间接管做种，请先在 qB 移除对应的 `ani-copy-…` 标签。qB 快照无法区分两次观察之间用户先恢复又暂停、最终状态与标签均未变化的情况。网络不可达时只能在恢复连接后核对。

### 逐文件操作和删除条件

通过带鉴权的 POST 读取 `/api/listAni`、`/api/config`、`/api/deliveryTasks`、`/api/recoveryHistory`（旧 qB 标签）和 `/api/recoveryFiles`（含 COPY 的逐文件记录）。后者的 `confirmed`、`earliest`、`next` 为毫秒时间戳，分别表示首次成功、最早可清理和下次检查时间。空的最早时间表示必需回执尚未齐全。更长的订阅保留期、占用及其他安全检查会继续延后实际删除。

网页核对后，对单个已登记文件向 `POST /api/recoveryDecision` 提交 JSON。前三项必须逐字使用所选记录的值。以下为脱敏结构示意。

```json
{"copy":17,"identity":"<该文件的完整身份>","destination":"/dest/Orbit S02E01.mkv","action":"CONFIRM_UPLOADED"}
```

- `CONFIRM_UPLOADED` 仅处理无 ID 的待确认、明确失败或已取消文件，写入人工回执、对象、确认时间和已知清理时间，并返回最新记录。仍在查询、已有回执或不能确认是否仍在读取的已知 ID 不接受此操作。其余附件未齐时保持无计划，最后一份回执落盘后再查看整集时间。
- `HOLD` 会保留异常文件并阻止本次下载的关联清理。需要人工复核。没有批量文件确认、自动解除保留或立即删除接口。
- 最后一份必需文件首次成功后至少保留两小时。20:00 正片成功、20:12 字幕成功，21:30 重复回执不会改变 22:12 的下限。旧配置超过两小时的延时继续生效。每五分钟检查一次，暂时无法核对时记录原因和下次时间。
- 仅处理登记文件，要求上传渠道、订阅上传和自动删除均开启。复核当前下载根目录、上传映射范围、相对路径、角色、文件标识、修改时间、大小和新登记的创建时间。通过安全目录句柄逐级禁止跟随符号链接。文件系统不支持时保留。删除前复核未过滤的 qB 清单，包括其他标签、暂停任务和同路径引用。任何占用、回执异常或无法核对均保留。清理不会向 OpenList 或 115 发请求。
- 已写删除意图后中断，重启发现原文件不存在则记为已清理，身份变化转人工，原文件仍在则重新检查全部条件。保留成功状态、种子、标记与未登记文件。目录句柄保护父目录，普通文件系统无法原子地将最终文件身份比较和删除合并，下载目录应限制其他写入者。

## 07 RSS 调度与失败重试

`ani.v2.json` 在每条订阅的 `rssChecks` 下以稳定的 `sourceId` 为键保存检查记录。备源重排不改变键，删除来源时移除对应记录。普通编辑保留服务端记录。旧订阅首次读取时沿用 `lastRssCheckTime` 和 `lastRssScheduleTriggerTime`，产生分源记录后只用分源记录判断是否到期。所有时间均为 Unix 毫秒，0 表示没有对应时间。

| 字段 | 含义 |
| --- | --- |
| `lastAttempt`、`lastSuccess` | 该来源发起请求、最近一次成功解析的时间。空频道和全部过滤都算成功 |
| `completedSlot`、`pendingSlot` | 已成功处理的计划时间、失败后待处理的计划时间。跨午夜或重启后合并到最近一个到期时段 |
| `failures`、`nextRetryAt`、`error` | 连续失败次数、最早自动重试时间、HTTP 状态或错误类别。成功后清零并移除错误 |

- 新配置默认间隔 30 分钟，现有 `rssSleepMinutes` 保持原值。按 Asia/Shanghai 计算周计划，星期日为 1、星期一为 2。到期的计划、间隔、重试和手动请求可合并。手动刷新可提前检查，未到期的计划仍保留。自动重试依次等待 1、5、15 分钟并分别增加 0 至 5 秒随机延迟，此后按全局间隔重试。
- 新增、手动和自动检查共用订阅执行锁。排队时记录各来源状态，轮到执行时跳过等待期间已检查过的来源，有新到期时段时重新判断。停订清除待重试时间和待处理时段，提交前再核对启用状态。预览仍走独立只读入口。
- [DownloadService](ani-rss-application/src/main/java/ani/rss/service/DownloadService.java) 的 `DownloadAniResult.sources()` 保留主源和活动备源各自的触发原因、别名、结果及检查记录。`SUCCESS`、`EMPTY`、`FILTERED` 均推进成功时间，`ERROR` 只记录状态码或错误分类。整轮返回 `SUCCESS`、`PARTIAL`、`FAILED` 或 `SKIPPED`。08 可通过 `candidates()` 复用本轮候选，按来源顺序保留同集备选。
- 投递沿用 04 的禁令与领取检查，同一轮按逻辑集号和种子分别防重。`addedCount` 只统计确认接单的下载，`notAddedCount` 和 `deliveryError` 单独报告投递问题。拒绝和待确认的详细状态仍查下载任务库，不触发 RSS 快速重试。qB 投递阶段串行执行以维持全局并发限制。
- [时钟测试](ani-rss-application/src/test/java/ani/rss/task/RssTaskTests.java) 覆盖周日、周一、跨午夜、退避和休眠。[模拟服务测试](ani-rss-application/src/test/java/ani/rss/baseline/LegacyBaselineTests.java) 覆盖 23:31 至 23:38 的逐源请求、全源失败后重载、预览、并发、停订和 qB 添加次数。

## 08 本地缺集与自动补集

### 从订阅列表开始

点订阅卡片上的进度按钮，或在「管理 → 逐集进度」查看每集依据。旧订阅首次使用先刷新 RSS，核对起点和差异。新订阅只有第 1 集且无历史证据时可直接追更。历史导入、映射变化、总集数下调或新出现超过 5 集的缺口要先预览。进度预览使用本地已抓取的候选，不刷新订阅、不消耗 RSS 时段。

1. 设置起点，默认 1。「确认已播至」填 0 使用已有证据。孤立大号需要核实，先行、未播、延播和跨季条目不会单独推进范围。可用逗号分隔延播集号，复播后从列表中移除。变更后先点「预览范围」。
2. 例如从 07 开始，有 07、09 的旧标记。勾选已自行核实的 07、09，点「确认范围及历史」。这只保存追番记录。08 如果有允许的资源，可点「补指定集」或「执行一轮」，也可等待下一次正常检查。无资源时等后续 RSS。待确认的旧标记可明确选择补指定集。已在途、成功或被禁止的集无法重复投递。
3. 「仅重试上传」复用原文件清单。明确失败先人工核对目标无残留再确认重试。已受理且查询暂停的任务只继续查原 ID。提交结果不明且无 ID 的任务仍交给 05、06 逐文件处理。历史勾选不会创建上传回执或清理任务。
4. 全局「自动禁用订阅」打开时，每次到期先检查是否已经结束。已结束则停止抓取，保留手动启用开关，规则解除或总数上调后可重新追更。手动暂停一直有效。没有搬移或归档步骤。

### 证据与存储

- [EpisodePlan](ani-rss-application/src/main/java/ani/rss/service/EpisodePlan.java) 用订阅、季、类型、逻辑号分组。主源 28 偏移 −27 与备源 01 合并。存储的源号、文件号、标记号各自只计算一次。标记或文件无法唯一对应逻辑集时需核对。12.5 单列。正片源中的 SP、OVA、总集篇和合集不计入正片。多视频种子不走单集补集，合集按能确认归属的文件核对。磁链在 qB 获取元数据前没有文件清单。
- 每条订阅的 `tracking` 随现有 JSON 快照保存，普通编辑和同名替换保留服务端记录。范围由 `start`、`aired`、`observed`、`deferred` 和 `previousTotal` 约束。历史确认、批量授权和映射分别存为 `history`、`approved` 和 `mapping`。候选缓存优先保留最新抓取的 1000 项，可能含私有 RSS 链接，不在列表中传回。来源、偏移、模板或筛选条件变化会废弃不适用的候选。仅有旧种子且无法关联集号时不推测归属。
- [EpisodeSnapshot](ani-rss-application/src/main/java/ani/rss/state/EpisodeSnapshot.java) 在同一事务读取下载、文件、复制与历史。结合本地目录及最近一次常规 qB 扫描判断。执行时重新核对 qB，复用 04 领取和提交锁。每轮串行处理至多两集，优先最新集，再逐集择主源、可用备源或缓存。手动补集保留延迟、暂停、筛选和禁令。
- 开启上传时检查每个必需文件的成功回执。关闭时看下载完成记录。已清理的文件不会抹去成功结果。未登记的视频仅凭文件名无法证明完整，先保留并提示核对。有完整清单且后来开启上传时，重新验证文件身份和目标，只补建缺失的复制任务。
- 总集数未知不自动结束。已知总数时逐集检查起点至总数。整集禁下会显示「按设置结束」及跳过数，仅种子被禁则等待其他候选。历史确认只计入收录。02–13 不能填补 01，13 越界单列。

### 接口和隔离验收

带鉴权 POST `/api/episodeProgress`，提交 `{"id":"sample-late","action":"PREVIEW","range":{"start":7,"aired":0,"deferred":[]}}`。省略 range 读取保存的范围。执行时 POST `/api/episodeAction`，带上订阅 id 和本次预览的 revision。CONFIRM 带上预览的 range 和勾选的 history 数组。RUN 执行一轮，DOWNLOAD 和 UPLOAD 各带指定 number。范围或任务已变更时刷新预览。LOCAL、DELIVERY 只允许读取。MANUAL 和 NORMAL 可执行单条操作。

[逐集回归](ani-rss-application/src/test/java/ani/rss/baseline/LegacyBaselineTests.java) 覆盖多源偏移、旧标记、禁令、历史重载、范围变更、大批量确认和并发补集。[上传回归](ani-rss-application/src/test/java/ani/rss/baseline/DeliveryTests.java) 模拟关闭上传时完成下载、开启后补传、复制失败、仅重试上传、成功后移除源文件。判缺、任务登记和清理对 OpenList 的请求均为 0。上传阶段提交 2 次、按 ID 查询 2 次，qB 新增 0 次。

## 快照和故障恢复

启动在调度前恢复 `.switch`，校验 JSON、库版本、表结构、完整性和引用。旧格式先在 `.batches/<操作 UUID>/new` 缓存转换结果。转换差异写入 `report.txt`。启动升级仅切换两个 JSON 和新库，原目录树原地保留。导入 ZIP 按整批替换，缺失的旧目录恢复为空，绝不继承现有库。新 ZIP 以 `manifest.json` 记录所有数据文件的 SHA-256，旧 ZIP 检查路径、清单范围、长度和 CRC。校验和用于发现损坏，请只恢复可信来源的备份。

- 导出与定时备份使用同一快照入口，在写入锁内用 SQLite `VACUUM INTO` 生成独立副本，包含已提交的 WAL 内容。范围为两个 JSON、state.db、可选 database.db、torrents、files、img。定时任务先写临时文件，成功后改名再清理过期 ZIP。
- 导入校验完成后排空请求、调度线程与已排队异步操作，关闭旧重命名缓存连接。先持久化切换清单和日志，再逐项把原数据改名到 `before/`，最后重新加载并提交。保留成功导入的原 ZIP、切换前副本和报告。目录含凭据，应限制访问并按可用空间管理，不纳入自动导出的 ZIP。
- 切换失败会回滚后按原运行状态恢复调度。若进程中途退出，保留整个配置目录，先停写并另做副本，修复磁盘空间或权限，再用同版本启动。存在 `.switch` 时依 `plan` 回滚，已提交批次直接校验。不要单删日志、WAL、某个 JSON 或 state.db。
- 遇到更高版本或引用损坏，请使用兼容程序，或停写后在隔离目录恢复最近通过验证的整批备份。需回到旧版时取对应 `before/` 的全部已替换成员，并保留同一时点未切换的目录。旧程序不能直接读取新版订阅对象。

## 回归入口

在仓库根目录执行 `./docker/test-baseline.sh`。依赖与隔离方式见 [01 基线](BASELINE-v1.8.md)。[状态测试](ani-rss-application/src/test/java/ani/rss/state/) 覆盖领取、重放、偏移、独立回执、过期意图、保留期、切换中断、重载失败、损坏 ZIP、未知版本与 WAL 并发导出。[接口测试](ani-rss-application/src/test/java/ani/rss/baseline/ImportTests.java) 覆盖旧 ZIP 连续导入、过期表单和定时备份回读。断电通过构造中途切换的文件系统状态模拟，空间不足通过暂存阶段注入 I/O 异常模拟。

2026-12-29 断网回归共 23 项通过，含原有 10 项和新增 13 项。连续导入 v18 ZIP 后仍为 3 条订阅、2 个旧标记、1 份种子、0 个任务。导入接口用例的模拟服务请求为 0。已验证清单正确但库损坏、引用悬空、版本过高均在暂停调度前被拒绝。并发导出的两份 WAL 快照均独立通过启动校验。
