# ani-rss v1.8 基线与回归

核对日期为 2026-12-29。以下测试描述 v1.8 源码的旧行为。后续变更预览、禁下和完成判定时，应在对应任务中调整断言。保留本页的历史观察。

## 版本与回退依据

| 核对项 | 结果 |
| --- | --- |
| 本地 `master`、`HEAD`、`v1.8`、`origin/master` | `60fe6c39ec1d9ed6f0e7a66a63ae25ddca4add02`，开始时工作树干净 |
| [远端仓库](https://github.com/PinkMagicFly/ani-rss) | `git ls-remote origin refs/heads/master refs/tags/v1.8` 两行均为上述完整提交 |
| 运行容器与本机镜像标签 | `ani-rss` 运行中，`ani-rss:custom-v1.8`，linux/amd64，创建于 2026-07-18 01:25:19 UTC |
| 容器引用的镜像 ID 和标签所指 ID | `sha256:e70297b956e898172a8384c83c04067d7b99279aa431558d44324ac875a11d43` |
| 容器内 `/usr/app/ani-rss.jar` SHA-256 | `c42fb44d2f32e8a1757ff4f43aab7c7173bbef83206aeaf87a44a05fb4ac13f2` |
| JAR 内 `META-INF/maven/ani.rss/ani-rss-application/pom.properties` | `3.0.24`，与根 POM 一致 |
| JAR 内 `BOOT-INF/classes/build_info` | 两行分别为 `68cb7f51` 和 `master`。本地该短提交对应 `v1.5`，工作区忽略的 build_info 也是这个值 |
| 配置目录 | 挂载目标 `/config`，文件名 `config.v2.json` 和 `ani.v2.json`，另有 `torrents/`、`files/`、`backup/` 等目录。只核对了名称 |

**运行 JAR 记录的提交与 v1.8 标签不同。** 无法单凭该字段确定整个 JAR 的源码来源。精确回退以已保存的镜像 ID 和 JAR 校验值为准。源码核验可用下面的命令，单独检出时选择尚不存在的工作树目录。

```bash
git rev-parse HEAD 'v1.8^{}' origin/master
git ls-remote origin refs/heads/master refs/tags/v1.8 'refs/tags/v1.8^{}'
git worktree add --detach ../ani-rss-v18-source 60fe6c39ec1d9ed6f0e7a66a63ae25ddca4add02
```

新测试位于当前开发工作树。历史标签本身不含这批测试。

## 独立运行

在仓库根目录运行后端套件。需要本地 Docker、预先缓存的 Maven 构建镜像、依赖和插件。脚本默认使用 `maven:3.9-eclipse-temurin-25-libatomic` 和 `$HOME/.m2/repository`，可通过 `MAVEN_IMAGE` 和 `MAVEN_REPO` 指定其他本地镜像与缓存绝对路径。

```bash
./docker/test-baseline.sh
```

容器禁止拉取、断开外部网络、只读挂载 POM、后端 src 和依赖缓存。构建产物随容器销毁。缺少依赖时离线失败。测试在临时目录解压样例，禁用后台订阅、通知与上传。每例使用独立的回环随机端口，Java 默认代理选择器仅允许该端口，未知路由返回 404。测试结束后还原静态配置、订阅、下载器与代理选择器。邮件模板测试单独渲染，不启动 Spring 服务。

已有 JDK 和 Maven 时也可在隔离环境单跑新类。项目编译目标为 Java 17，本次使用 JDK 25。保留 `-am` 以解析 UI 模块。

```bash
mvn -o -pl ani-rss-application -am -Dfrontend.skip=true -Dexec.skip=true \
  -Dtest=LegacyBaselineTests -Dsurefire.failIfNoSpecifiedTests=false test
```

前端使用 UI POM 中的 Node 25.2.1、pnpm 10.33.0。准备好依赖后，测试和构建可分别运行。已有 node_modules 时可跳过安装。仓库忽略 pnpm 锁文件，离线安装需要本地依赖缓存。

```bash
cd ani-rss-ui
pnpm install --offline
pnpm test
pnpm build
```

若本机只有 Maven 前端插件安装的 Node 和 pnpm，可在 UI 目录用以下命令。测试用 Vue 编译器执行 Preview.vue 的 setup，通过 Node VM 替换 HTTP 模块，不启动开发服务器，不使用 Vite 的代理。

```bash
export PATH="$PWD/node:$PATH"
node node/node_modules/pnpm/bin/pnpm.cjs test
node node/node_modules/pnpm/bin/pnpm.cjs build
```

后端独立编译和本地打包均从仓库根目录执行。打包前先构建 UI，确认 `ani-rss-ui/dist/index.html` 存在，使用干净的 target 目录。

```bash
mvn -o -pl ani-rss-application -am -Dfrontend.skip=true -Dexec.skip=true compile
test -s ani-rss-ui/dist/index.html && \
  mvn -o -pl ani-rss-application -am -Dfrontend.skip=true -Dexec.skip=true -DskipTests package
jar tf ani-rss-application/target/ani-rss.jar | grep 'BOOT-INF/lib/ani-rss-ui-'
jar tf ani-rss-ui/target/ani-rss-ui-3.0.24.jar | grep 'META-INF/dist/index.html'
```

`frontend.skip` 跳过 Node 安装和前端重建。`exec.skip` 跳过 generate-resources.sh、更新器下载和校验文件生成，build_info 可能沿用旧值或缺失。这组命令仅用于本地验证，不用于发布或替代运行镜像。无需启动应用或连接在线服务。

## 样例与观测

[样例目录](ani-rss-application/src/test/resources/v18/) 中的两个 JSON 为手写最小旧配置。运行 `python3 ani-rss-application/src/test/resources/v18/generate.py` 可按固定内容重建 5 份 RSS、5 个单文件种子、2 个空标记和 ZIP。种子使用合成字节计算分片摘要与 InfoHash。所有地址使用 fixture.invalid，测试按需替换为当前模拟服务地址。ZIP 只含两个 JSON 和 Late 的历史缓存，固定时间戳，SHA-256 为 `5ff73df6e8fb10685cdc2217ede5b28d020c9260704e43eb943eb1cbe5480bbf`。**不要将测试 ZIP 导入在线实例。**

[后端测试](ani-rss-application/src/test/java/ani/rss/baseline/LegacyBaselineTests.java) 对 [本地服务](ani-rss-application/src/test/java/ani/rss/baseline/LocalServices.java) 按方法和路径计数，每例比较完整请求表。下表为 v1.8 实测结果。

| 场景 | 旧行为及证据 |
| --- | --- |
| Orbit 主源与两条备源 | 调用 AniController.previewAni 只请求主源 1 次，返回 1、12.5 两条主源记录。单独调用备源解析，Mirror 与主源同 hash 不同链接，Alternate 同集不同 hash |
| 负偏移 | 主源 28 偏移 −27，备源 01 无偏移。BOTH 文件号和标记号均为 1，RENAME 分别为 1 和 28，EPISODE 分别为 28 和 1。主源 39.5 映射到 12.5 |
| 旧 notDownload 为 [1] | 打开 skip5 排除半集，三个源各查 1 次，3 个候选均跳过。qB 登录与查询各 1 次，种子请求和添加均为 0，未产生标记 |
| 清除上述禁下 | qB 添加 1 次，收到添加时 S02E01.episode 已存在。模拟进度 0%，状态 downloading，媒体目录尚不存在，当前进度已记为第 1 集。含校验请求共查询 qB 4 次 |
| OVA 与中途追番 | OVA 使用独立路径且无季集标记。Late 仅有 7、9 的标记和第 9 集的种子，旧遗漏检测仅报告 8 |
| Server酱和 OpenList | 独立探测仅请求本地 send、fs/copy、fs/list 各 1 次。其他用例这三类请求均为 0。这里只验证模拟响应和计数，上传与消息业务留给后续任务 |
| [前端测试](ani-rss-ui/test/preview.test.js) | 预览 1 次，批量禁下按集去重。提供同集另一种作为选择输入可解除第 1 集禁令，保留 12.5。测试范围是组件逻辑，不包含浏览器渲染 |

本次离线后端 10 项通过，其中新增 6 项。前端 1 项通过，Vite 构建和 Maven 打包成功，已核对内嵌 UI JAR 和 index.html。Node VM 模块和 Mockito 动态加载代理存在运行时提示，Vite 提示部分分块大于 500 kB。

## 单服务回滚

已在仓库外的本机镜像备份目录保存 `v1.8-e70297b956e8/ani-rss-custom-v1.8.tar.gz` 和 `SHA256SUMS`。使用 docker image save 保留运行 ID 和固定标签。压缩包 SHA-256 为 `e0edf70ecd268c10943f761589e42a3fb279c48e7dcf43ef1cef82e8cdbf290b`。已核对压缩包、归档内各 blob、镜像索引、标签和镜像层中的 JAR。未在生产执行 load、重启或回滚。

1. 本次仅增加回归资产，在线服务无需变更。未来升级前应先停写并单独保存匹配时间点的部署文件、配置目录和共享下载目录状态，协调 qB 的任务状态。镜像归档不含挂载数据。
2. 在隔离恢复环境进入上述归档目录，校验文件。若同名标签已指向其他 ID，暂停并换用干净环境。已有正确镜像时跳过加载。
3. 仅在目标环境恢复匹配的旧数据副本与挂载。保留共享下载目录原有的两个挂载目标。缺少匹配快照或校验失败时停止恢复，不将新版数据交给旧版写入。
4. 用已核对的旧 Compose，确认服务镜像为 ani-rss:custom-v1.8，禁用拉取，先在无生产出口的环境验证。确认配置、缓存、共享路径及 qB 状态一致，再安排切换。不要让两个实例同时写同一份数据。

```bash
# 在隔离恢复环境的归档目录执行。加载前核对上文的 SHA-256。
set -eu
sha256sum -c SHA256SUMS
expected=sha256:e70297b956e898172a8384c83c04067d7b99279aa431558d44324ac875a11d43
if ! docker image inspect ani-rss:custom-v1.8 >/dev/null 2>&1; then
  docker image load -i ani-rss-custom-v1.8.tar.gz
fi
test "$(docker image inspect ani-rss:custom-v1.8 --format '{{.Id}}')" = "$expected"
# 恢复并检查数据、网络和 Compose 后，在对应部署目录按需执行
# docker compose up -d --pull never --no-build --no-deps ani-rss
# docker inspect ani-rss --format '{{.Image}}'
```
