# 09 后端接口与配置交接

与 08 对比，删除 13 个 HTTP 接口，保留 58 个。路径均带 `/api/` 前缀。10 需要同步旧表单和操作入口，尤其是两个输出的设置。09 不单独部署。

## 移除的接口与 10 的页面改动

下表页面相对于 `ani-rss-ui/src`。删除 `js/http.js` 中相应的请求，以及 `js/config.js`、`js/ani.js` 中相应的默认值和导入导出字段。

| 方法 | 路径 | 10 的处理 |
|---|---|---|
| POST | `update` | `config/About.vue` 只展示本地版本，移除 `home/App.vue`、`home/Config.vue` 更新角标和 `config/basic/Other.vue`、`config/Proxy.vue` 的更新设置 |
| GET | `custom.js`、`custom.css` | 09 已删除注入与静态占位文件，清理 `config/basic/Page.vue` 的编辑入口，保留应用样式 |
| POST | `rate`、`setRate` | 删除 `home/BgmRate.vue` 和 `home/List.vue` 中的账户评分操作，保留条目评分 |
| POST | `meBgm`、`bgm/oauth/callback` | 删除 `config/basic/BangumiMe.vue` 和 `config/basic/Bangumi.vue` 的授权、令牌与同步操作。独立回调页和 Vite 入口已删除 |
| POST | `getEmbyViews`、`embyWebHook` | 移除 `config/notification/EmbyRefreshNotification.vue`、Bangumi 联动提示及回调地址 |
| POST | `scrape` | 清理 `home/Ani.vue` 和 `config/basic/Add.vue` 刮削和 Plex 选项 |
| POST | `getTgUpdates` | 删除 `config/notification/TelegramNotification.vue` 和聊天 ID 查询 |
| POST | `verifyNo`、`tryOut` | 删除 `config/{Afdian,AfdianDialog,TryOut}.vue`、`other/AfdianPrompt.vue` 及 `home/{Add,Ani,Config}.vue` 等引用 |

还需清理以下共用入口。

- `config/Download.vue`、`config/basic/Trackers.vue` 只保留 qBittorrent，移除离线下载器、完结迁移和 AList 刷新。`config/PrioKeys.vue`、`home/Ani.vue` 删除优先关键词及单订阅迁移覆盖。保留正则、17 个 RSS 模板、源顺序、OVA 及按本地进度停订。
- `config/Notification.vue`、`config/NotificationConfig.vue` 和 `js/notification-type.js` 改读写两个独立数组。`config/notification/` 删除 Mail、Telegram、Shell、Webhook、System、EmbyRefresh、FileMove 组件。保留 ServerChan，将 OpenListUpload 移到上传设置。旧页面的 `notificationConfigList` 不再写入设置。
- `home/Ani.vue` 增加 `totalEpisodeNumberLocked` 开关。锁定后定时更新和手动强制获取均不改总数。旧订阅缺失时为 false。手动编辑总数仍可保存。

## 保留的接口

除标明 GET 的四个接口，其余均为 POST。恢复模式访问限制不变。

| 用途 | 路径 |
|---|---|
| 订阅 | `addAni`、`setAni`、`listAni`、`deleteAni`、`batchEnable`、`importAni`、`rssToAni`、`previewAni`、`refreshAni`、`refreshAll`、`downloadRules`、`downloadPath`、`refreshCover`、`updateTotalEpisodeNumber` |
| 合集和进度 | `getCollectionSubgroup`、`previewCollection`、`startCollection`、`episodeProgress`、`episodeAction` |
| 状态与投递 | `torrentsInfos`、`deleteTorrent`、`deliveryTasks`、`retryUpload`、`continueUpload`、`resendMessage`、`recoveryMode`、`recoveryFiles`、`recoveryHistory`、`recoveryDecision` |
| 资料 | `searchBgm`、`getAniBySubjectId`、`getBgmTitle`、`mikan`、`mikanGroup`、GET `mikanCover`、`getThemoviedbName`、`getThemoviedbGroup` |
| 文件与播放 | GET `file`、`upload`（网页传文件或转 Base64）、`playList`、`getSubtitles` |
| 设置与连接 | `config`、`setConfig`、`clearCache`、GET `exportConfig`、`importConfig`、`downloadLoginTest`、`trackersUpdate`、`testProxy`、`newNotification`、`testNotification` |
| 系统 | `about`、`stop`、`login`、`testIpWhitelist`、`logs`、`clearLogs`、GET `downloadLogs` |

`about.data` 只有 `version`。`config.data` 仍提供本地 `buildInfo`。`newNotification` 返回默认停用的 Server酱表单。`testNotification` 仍需显式传 `notificationType`，`SERVER_CHAN` 使用本地样例发送，`OPEN_LIST_UPLOAD` 仅检查回环地址与密钥格式。其他值拒绝。`downloadLoginTest`、`trackersUpdate` 只接受 `downloadToolType=qBittorrent`。

## 旧 JSON 和 ZIP

沿用 [状态格式及恢复步骤](STATE-v1.md)。无版本的配置先按 `notificationConfigList[].notificationType` 分流。版本 1 仍在两个数组的磁盘条目中保留类型标识。API 由数组名区分用途。导出重新序列化已校验模型，原始快照仍需保密。

| 旧字段 | 读取与写回 |
|---|---|
| `downloadToolType`、`downloadToolHost`、`downloadToolUsername`、`downloadToolPassword` | 类型缺失、为空或非 qB 时清空这四项，暂停投递及 Trackers，重新配置后再启用 |
| `OPEN_LIST_UPLOAD` | 迁入 `uploadSettings`。保留 `enable/retry/comment/sort`、`openListUpload` 前缀的 Host、ApiKey、Path、OvaPath、LocalPathPrefix、LocalOpenListPathPrefix、NoOverwriteConfirmed。缺连接、映射或目标时停用。旧 DeleteLocalFile、DeleteOldEpisode 和事件选择不产生清理授权 |
| `SERVER_CHAN` | 迁入 `messageSettings`。保留 `enable/retry/comment/sort`、`statusList`、`notificationTemplate`、`serverChanTitleAction`、`serverChanType`。标准版只用 `serverChanSendKey`，³ 版只用 `serverChan3ApiUrl`。过滤未知事件，无有效事件、类型或认证信息时停用 |
| 全局 `upload`、订阅 `upload` 和 `message` | 分开读取。旧格式缺失或 null 的开关保持关闭。全局值用于新建订阅。订阅的 `customAlistPath`、`alistPath` 仍作为 `customUploadEnable`、`customUploadPathTarget` 的别名 |
| `notificationConfigList` 其他渠道 | 过滤未知类型、空行及已删除渠道。两条同类启用配置拒绝导入。旧格式停用条目不迁移凭据 |

忽略并停止写出的字段包括以下几组。

- 下载和整理涉及 `provider`、`alistDownloadTimeout`、`alistDownloadRetryNumber`、`alistRefresh`、`alistRefreshDelayed`、`priorityKeywordsEnable`、`priorityKeywords`、`customPriorityKeywordsEnable`、`customPriorityKeywords`、`completed`（配置或订阅）、`completedPathTemplate`、`customCompleted`、`customCompletedPathTemplate`、`tmdbIdPlexMode`、`scrape`。保留 qB 进度的同名字节数和用户明确修改保存位置的功能。
- 账户和更新涉及 `bgmTokenType`、`bgmToken`、`bgmAppID`、`bgmAppSecret`、`bgmRefreshToken`、`bgmRedirectUri`、`expirationTime`、`verifyExpirationTime`、`outTradeNo`、`tryOut`、`githubToken`、`github`、`customGithub`、`customGithubUrl`、`autoUpdate`、`customCss`、`customJs`。
- 已删通知涉及 `mail*`、`telegram*`、`webHook*`、`emby*`、`fileMove*`、`systemMsg`、`shell`、`aliveLimit`。不再按反射注册渠道。

## 外部请求与保留依赖

- Bangumi 使用公开搜索、条目、剧集，保留请求节流、条目与集标题缓存。[条目详情](https://github.com/bangumi/api/blob/master/open-api/v0.yaml#L321-L350)允许匿名获取，评分只取 `rating.score`。[剧集接口](https://github.com/bangumi/api/blob/master/open-api/v0.yaml#L483-L538)按正片类型读取 `total`，集标题每页最多 200 条，分页失败时不缓存残缺列表。蜜柑列表按 Bangumi 链接或唯一的蜜柑 ID 到条目 ID 的关联复用缓存和订阅分数。无匹配或关联冲突时无评分，不按标题猜测，不逐条联网。请求失败和无效分数、集数均保留有效旧值。
- Emby 和完结迁移已经删除。蜜柑评分不再调用赞助服务，配置不再返回授权状态。后端无 Afdian、TryOut 依赖，也没有添加固定成功值。应用登录、API Key 和 `uuid` 仍用于本地认证。
- qB 保留登录、限速、比率、做种、改名、标签、Tracker 列表和提交。OpenList 仅复制和按 ID 跟踪。Server酱按事件入持久队列。保留原 RSS、蜜柑、封面及 TMDB 查询，包括用户开启罗马音时的 AniList 回退。通用代理仍可配置。
- `ebml-reader` 供 MKV 内封字幕使用，`thymeleaf` 供 `BaseController.writeHtml` 渲染错误页。`tmdb-api` 保留查询和季集映射。删除邮件、CommonMark、Launch4j、托盘图标和更新器。容器缺 JAR 时退出。保留本地构建信息、JAR 校验文件、许可证和归属信息。

## 隔离验收

`./docker/test-baseline.sh` 使用禁网容器。新增测试覆盖旧 ZIP 的空值、未知枚举、冲突和导出，Server酱两种认证字段、模板、连接测试、播放列表与字幕、封面刷新失败、TMDB 模拟查询和命名、蜜柑关联、总集数锁定和 201 集分页中断。

`BackendScopeTests` 遍历全部 Spring 定时方法并运行一轮 Bangumi 更新。模拟请求清单为 Tracker 列表、qB 版本、登录、读取和写入偏好各 1 次，公开条目 2 次。其中一次返回 403，原评分和总数保留。无 Authorization、令牌刷新、更新检查、废弃通知、赞助或上传请求。另测 Server酱连接只调用模拟发送地址 1 次。其余 RSS、上传、恢复和清理沿用 01–08 的模拟回归。尚未验证真实服务和晚间链路。
