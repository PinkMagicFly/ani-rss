# ani-rss v1.12 候选版本

从 [v1.8](BASELINE-v1.8.md) 升级。基线源码提交为 `60fe6c39ec1d9ed6f0e7a66a63ae25ddca4add02`，旧运行镜像记录 Maven 3.0.24、build_info 68cb7f51。精确回退请使用原镜像 ID 和同批旧数据。

## v1.12 做种恢复与播放

- qB 接受暂停命令后可能稍晚才更新状态。程序会在本次操作内短暂复查，确认任务、添加时间、目录和专用标签均匹配才自动恢复。请求结果未知、重启中断或标签变化时仍保留文件，任务页会提示检查做种状态。
- 修复视频字节范围的末字节缺失和单字节请求返回整文件的问题，支持尾部区间和超出范围时的 416 响应。
- Bangumi 分集请求超时延至 10 秒，失败仍可使用条目集数。保留原有两小时清理下限和同名保护设置。数据版本不变。

## v1.12 删除订阅

**永久删除包括未上传、未完成、做种中及人工保留的专属媒体。** 仅暂停追番请选择停订。确认框会列出任务、文件、空间估算、上传风险与冲突。需同时升级前后端。单删与批删先确认清单，再同步核对 qB、逐文件清除、处理应用备份和本地记录。网盘文件保持原状。共享冲突和未知外部结果必须先核对。失败后从列表的续办入口继续，勿自行清除待办或从旧快照覆盖。

保留 v1.8、v1.9、v1.10。旧版退役记录只列为待核对。独立快照、宿主日志和历史下载的人工核查范围见[恢复说明](STATE-v1.md)。重新添加会获得新 ID。

## v1.10 添加订阅

从 [v1.9](https://github.com/PinkMagicFly/ani-rss/releases/tag/v1.9) 继续。蜜柑与其他 RSS 都可以同时给出 Bangumi、TMDB 链接。先点「读取资料」，核对封面、名称和季号后再保存。手填名称优先。修改链接会回到第一步重新生成草稿。

- Bangumi 支持 bgm.tv、bangumi.tv 和 chii.in 的 /subject/编号。蜜柑可沿用页面关联。手填链接优先于蜜柑关联。只有名称时先在 Bangumi 搜索，选取唯一的同名条目。
- TMDB 接受 /tv/编号、/tv/编号/season/季号 和 /movie/编号，支持标题后缀和语言参数。只给 TMDB 链接时按该条目读取。双链接时优先使用 Bangumi。名称与封面已有值时只保留 TMDB 关联，不请求 TMDB。旧配置中的自动使用 TMDB 标题开关不再覆盖此顺序。编辑页仍可手动获取和选用 TMDB 标题。
- 缺名称或封面时，先按提供的 TMDB ID 补缺。没有 TMDB 链接时才按名称搜索，自动匹配要求唯一、标题相同且符合动画筛选。无法区分同名作品时请填写条目链接。服务返回的 ID 必须与请求一致。两个站点的 ID 互不通用，无法自动证明两条链接属于同一作品，请在确认前核对。
- 保留 Bangumi 已有的名称、评分、日期与集数。仅在补缺时顺带使用 TMDB 已返回的基础字段，剧集数只取对应季。不会为演员、海报集、背景或媒体库文件发请求。封面按需缓存一张，使用 [TMDB 的图片路径规则](https://developer.themoviedb.org/docs/image-basics)。下载失败或内容不符合图片格式时可回退，已有本地封面不因失败而删除。
- `POST /api/rssToAni` 新增可选 `title` 和 `tmdbUrl`，沿用 `bgmUrl`。返回草稿和缺失提示，不创建下载。保存时保留规范化的显式链接，不保存其查询参数。旧订阅无须补填。没有可用名称时需手填。尚未用真实站点验证跨境超时或限流。

## 变化与兼容

- 主备源合并预览，按种子或整集禁下。RSS 分源重试，依据本地记录补集、停订。上传和消息分别持久化。只跟踪未结束的复制 ID，清理要求逐文件凭据、保留期和引用检查。
- 前后端一起升级。支持 v1.8 的配套 JSON、旧备份 ZIP 及同批 schemaVersion 1 和 state.db user_version 1。无库的历史记录保留待确认，不据此补发或删除。多条同类启用配置、未知版本和批次冲突会阻止导入。升级前保存同一停写点的配置、缓存、共享文件和 qB 状态。
- 仅保留 qBittorrent、回环 OpenList 和 Server酱。确认目标存储拒绝同名覆盖后才能开启自动复制。结果不明的提交须人工核对。通知在响应丢失后可能重复送达。人工保留尚无解除接口。详见 [状态与恢复](STATE-v1.md)、[API 变化](BACKEND-09.md) 和 [界面限制](UI-10.md)。
- 在线升级前，在隔离副本的配置根目录创建内容为 `LOCAL` 的 `recovery.mode` 并启动检查。LOCAL 只读业务接口，转换会写入副本。按恢复说明分步放行。回退要停新版、核对新增文件和 qB 变化，再用旧镜像和原快照单独恢复。不要将转换后的目录交给旧版。

## 拉取与验证

在独立目录运行，先核对发布记录中的完整提交、压缩包 SHA-256 和镜像 ID。镜像归档不含挂载数据。已有同名标签时先核对 ID，避免覆盖。

```bash
set -eu
repo=PinkMagicFly/ani-rss
git clone --branch v1.12 --single-branch https://github.com/$repo.git source
gh release download v1.12 -R "$repo" -p ani-rss-v1.12-image.tar.gz -p SHA256SUMS -p manifest.json
sha256sum -c SHA256SUMS
test "$(git -C source rev-parse HEAD)" = "$(jq -r .commit manifest.json)"
id=$(jq -r .imageId manifest.json)
if ! docker image inspect ani-rss:v1.12 >/dev/null 2>&1; then
  docker image load -i ani-rss-v1.12-image.tar.gz
fi
test "$(docker image inspect ani-rss:v1.12 --format '{{.Id}}')" = "$id"
docker image inspect "$id" --format '{{json .Config.Labels}}'
```

## 从干净提交构建

根 POM 和子模块使用同一 v1.x 版本。下一版用 `./new_version.sh v1.12` 更新，核对远端标签未被占用后提交。使用全新检出目录、JDK 25、Maven 3.9、Python 3.10+ 和 Docker BuildKit。前端插件安装 Node 25.2.1、pnpm 10.33.0，按锁文件安装。首次运行需准备好 Maven、pnpm 缓存及基础镜像，离线复跑可设置 `MAVEN_ARGS=-o` 和 `npm_config_offline=true`。构建校验和运行镜像按 Dockerfile 摘要固定。运行时使用 Temurin 25 Ubuntu JRE，构建时检查 SecureDirectoryStream、JAR 和版本。缺少安全目录句柄的运行时会拒绝文件操作。

```bash
./package.sh
python3 docker/build-image.py
```

完整构建运行前端测试、Vite、后端测试、打包、JAR SHA-256 生成和内嵌 UI 检查。基线脚本跳过前端与资源生成，仅供回归。构建时间取生成 build_info 时的 UTC 时间。重建会产生新的时间及镜像 ID。设置的版本页、启动日志、JAR 与 OCI 标签可交叉核对。GitHub 手动工作流只做构建检查。发布时仅归档已通过隔离验证的同一镜像，保存标签、提交、架构、数据版本和校验值，不自动推送其他仓库、删除旧标签或部署。
