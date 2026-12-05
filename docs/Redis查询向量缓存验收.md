# §18 Redis 查询向量缓存：实现、配置与隔离验收

2026-12-05。本记录将源码事实、估算、隔离替身实测与待真实验证分别列出。缓存默认关闭；本轮不使用日常数据库、日常凭据或真实供应商，不代表生产部署或生产提速验收。

## 实现范围与调用链

`POST /api/customer-assistant/ask` 与 `POST /api/customer-assistant/conversations/messages` 在原校验、认证、账号额度和单实例并发许可之后，经 `KnowledgeRetrievalService.searchForCustomer(..., Supplier<Duration>)` 调用 `KnowledgeEmbeddings.customerQueryVector()`。该客户入口使用 `QueryVectorCache` 读取或保存已经校验成功的向量；其他 `queryVector()`、文档 `documentVectors()` 和内部工单建议不接入。

只保存“实际 Embedding HTTP `input[0]` → 有效查询向量”。没有答案、召回结果、知识可见性、权限、工单状态或会话上下文缓存。Embedding 成功即具备写入资格，后续 `NO_MATCH` 或 Chat 失败不使有效查询向量失效；Embedding 失败不写入。

会话规则保持原样：问题在原入口 `strip()`；`CustomerConversationContext.resolve()` 从保留历史反向寻找最近的非短追问主题，`retrievalText()` 用一个 `\n` 拼接主题与当前追问。没有模型改写。以下两个最终输入使用不同键；同一最终输入允许跨账号和会话复用：

```text
怎么申请退款？\n那要等多久
怎么重置密码？\n那要等多久
```

命中仅省去本次 Embedding。仍按当前 PostgreSQL/pgvector 状态召回、先做可见性过滤再取 TopK、筛相关度、调用 Chat、复核全部送入 Chat 的来源版本，并核对会话完成时仍有效。模型调用不持有数据库事务或连接。问答不写工单、消息、历史或内部建议。

## 键与版本

结构为 `qe:1:<environment>:customer-qa:<configuration SHA-256>:<text HMAC-SHA-256>`。完整键、文本 HMAC 和指纹不输出到生产日志或高基数指标。

配置指纹采用固定字段顺序、32 位大端字段数量与每字段 UTF-8 字节长度，再写入字段字节，避免分隔符歧义。字段覆盖格式标记、环境、`customer-qa`、无秘密的 provider 标识、实际 HTTPS endpoint 的 scheme/host/有效端口/原始 path、model、dimensions、space-version、input-version。仅有可被重新指向的 provider 别名不足以决定键空间，实际路由字段也参与指纹。

文本 HMAC 对最终 HTTP 输入直接使用 UTF-8 编码。缓存层不额外改标点、大小写或空白；独立摘要密钥不能使用 Embedding API Key。键中没有 API Key、Authorization、原始问句、历史主题、账号 ID 或会话 ID。TopK、最低分数和文档发布版本也不进入键。

`input-version` 默认 `strip-followup-topic-newline-v1`，覆盖原入口 strip、短追问识别、主题选取和换行拼接规则；修改这些规则必须同步升级该版本。`space-version` 是向量兼容性的显式声明。修改模型、端点、环境或任一版本后进入新键空间，旧键自然过期，不执行 `FLUSHALL`。

**查询缓存隔离不能迁移已有文档向量。** `KnowledgeEmbeddingProperties` 和 V6 均强制 `2048`，不能只改配置就换维度。换模型、换输出空间或同模型名换供应商也可能不兼容，须独立规划文档向量重处理、审核与切换；首版不增加文档向量空间版本表结构，也不实现在线迁移。缺少模型凭据仍沿用原不可用行为，不能由缓存命中绕过。

## 二进制载荷、TTL 与资源边界

Redis String 保存 **8268 B**：4 B magic、4 B 载荷格式版本、4 B 维度、32 B 配置指纹、`2048 × 4 = 8192 B` IEEE 754 float32、32 B 前述全部字节的 SHA-256。所有整数与 float32 均为大端。没有 Java 原生序列化、Base64 或 float16/int8 量化。

解码先检查固定长度，再核对 magic、格式、维度、配置指纹与校验和，之后才按受信配置分配向量。HTTP 与缓存复用向量校验：数量与维度正确；坐标均有限；双精度求平方范数，须满足 `Float.MIN_NORMAL <= normSquared < Float.MAX_VALUE`。拒绝零向量、单精度点积可能溢出的向量，以及损坏、截断、超长、错版本和错维度载荷。

读取采用 `GETRANGE key 0 8268`，最多收到 8269 B 载荷，超长值据此识别并回退；不会把任意大小的 Redis 值完整读到 Java 堆。RESP 头和答复同样有限制，长度声明不用于无界分配。每次读写只创建有界临时对象，没有 Java 堆内长期向量缓存。

写入使用单条原子 `SET ... PX ...`，无永久键。配置 TTL 为 1ms–24h，每次写入在其 90%–100% 间随机抖动；默认 21.6–24h。命中不续期。TTL 低于 Redis 毫秒精度的值由配置拒绝。

## 预算、故障与取消

原请求使用同一单调时钟截止时间。缓存读取前、模型发送前、写入前与返回后重新读取剩余预算，缓存不会把一份入场 Duration 反复用于后续阶段。

| 参数 | 默认 | 边界 |
| --- | ---: | --- |
| 读操作总等待 | 100ms | 包括连接、认证、读取；受当时剩余请求预算约束 |
| 单命令目标 | 50ms | AUTH、GETRANGE、SET 的单阶段上限，同时受操作总期限约束 |
| 写操作总等待 | 100ms | 包括连接、认证、SET；预算不足则跳过 |

初始候选50/20/20ms在本机Windows Docker的隔离第2轮出现缓存等待超时，冷缓存1000次得到202次HTTP，未达200次预期，该轮不通过。之后明确调整为100/50/100ms，在同一固定样例中验证逻辑；更长上限仍受原请求预算约束，目标部署环境应独立校准。

首版使用数字 IPv4 与非阻塞 NIO，每次操作独立连接，没有连接池等待、DNS 解析、客户端后台重连或无界命令队列。缓存操作期限包含键摘要、编码/解码与传输，传输内的选择器等待、建连、写出与读取共享绝对期限；中断退出、保留标志并关闭连接。启用组件构造时只初始化本地NIO/JCE provider，避免首次类加载集中到首个请求预算，不连接Redis；Redis不可用仍可启动。没有分布式锁、同键合并、预热或异步刷新。

Redis 不可用、超时或读到坏载荷视为未命中；重新检查请求预算及中断后，一个请求至多调用一次原 `embedForCustomer()`。模型异常不落入缓存故障 catch，不自动重试。缓存写失败不影响已成功向量使用，也不触发第二次模型调用；已过截止时间不返回成功。HTTP 继续通过 `ModelHttpExchange` 在超时和中断时取消底层 exchange，并拒绝迟到结果。

N 个已准入冷请求允许最多 N 次模型 HTTP，与无缓存基线一致，不能声称冷热点只发送一次。Redis 共享也不会共享账号配额、Caffeine 会话或并发名额；现有保护仍是单实例客户问答保护，不是供应商全局并发控制。

## 开启与关闭

应用配置前缀是 `app.knowledge.query-cache`。默认关闭时无需 Redis、密码、provider、环境名或摘要密钥；未改变原数据库和模型配置要求。

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `QUERY_VECTOR_CACHE_ENABLED` | `false` | 开启时校验全部必要配置 |
| `QUERY_VECTOR_CACHE_ENVIRONMENT` | 空 | 1–64 个字母、数字、下划线、点或连字符；首字符字母/数字，隔离 dev/staging/production |
| `QUERY_VECTOR_CACHE_PROVIDER` | 空 | 同上，无秘密的实际供应商/路由标识，不能填凭据 |
| `QUERY_VECTOR_CACHE_REDIS_HOST` / `PORT` | `127.0.0.1` / `6379` | 首版仅数字 IPv4；固定专用实例 DB0 |
| `QUERY_VECTOR_CACHE_REDIS_USERNAME` / `PASSWORD` | 空 / 空 | 可省略用户名使用默认用户；启用时密码必填 |
| `QUERY_VECTOR_CACHE_HMAC_SECRET` | 空 | 独立随机秘密，UTF-8 32–4096 B；不得复用模型 API Key，启用时发现两者完全相同则拒绝启动 |
| `QUERY_VECTOR_CACHE_SPACE_VERSION` | `1` | 显式向量兼容版本，标签规则同环境名 |
| `QUERY_VECTOR_CACHE_INPUT_VERSION` | `strip-followup-topic-newline-v1` | 输入处理规则版本 |
| `QUERY_VECTOR_CACHE_TTL` | `24h` | 1ms–24h，实际写入值为 90%–100% |
| `QUERY_VECTOR_CACHE_READ_TIMEOUT` | `100ms` | 1ms–1s 读总上限 |
| `QUERY_VECTOR_CACHE_COMMAND_TIMEOUT` | `50ms` | 1ms–1s 单命令上限 |
| `QUERY_VECTOR_CACHE_WRITE_TIMEOUT` | `100ms` | 1ms–1s 写总上限 |

关闭时设置 `QUERY_VECTOR_CACHE_ENABLED=false` 并重新启动/重建应用，回到原 Embedding 路径。旧缓存自然过期，数据库无需回滚或迁移。停掉专用 Redis 也会安全回退，但有每次故障等待开销，主动关闭开关更直接。代码未提供运行时管理接口。

### 可选 Compose

基础 `docker-compose.yml` 不启动 Redis。`docker-compose.query-cache.yml` 是显式 opt-in 叠加文件；只有添加它并启用 `query-cache` profile 才启动专用 Redis。应用没有 Redis 健康依赖或启动依赖。

Redis 仅接入项目内 `internal` 专网，没有宿主机端口。应用同时保留基础 default 网络供 PostgreSQL 和外部 HTTPS 模型调用。默认专网 `172.30.18.0/24`、Redis `172.30.18.2`，冲突时同时调整 `QUERY_VECTOR_CACHE_SUBNET` 和 `QUERY_VECTOR_CACHE_REDIS_IP`。该固定地址用于消除请求内 DNS 等待；不要连接其他项目的实例。

使用独立、访问受限、仓库外的配置文件和两个秘密文件：Redis 密码与 HMAC 分别独立生成，使用UTF-8文本且不加尾换行。该 overlay 的 Redis 启动脚本要求密码文件内容为 64 位十六进制文本，这是本部署夹具的约束；应用并无“密码必须十六进制”的限制。秘密只由挂载文件注入：Spring configtree 读取 `app.knowledge.query-cache.redis-password` 与 `.hmac-secret`；Redis 将密码写到容器临时权限 600 配置，进程命令行只有配置路径。不要运行会输出全部配置或容器环境的命令。

```powershell
# 此处使用已有隔离环境的配置与镜像，不读取仓库日常 .env。
$cacheEnvFile = '<仓库外独立运行配置的绝对路径>'
$cacheCompose = @('--env-file', $cacheEnvFile, '-p', 'zhishu-query-cache-demo',
    '-f', 'docker-compose.yml', '-f', 'docker-compose.query-cache.yml',
    '--profile', 'app', '--profile', 'query-cache')
docker compose @cacheCompose config --quiet
docker compose @cacheCompose up -d --build --wait --wait-timeout 120
docker compose @cacheCompose ps
```

运行配置在基础数据库/JWT/模型配置之外增加下列非秘密值与秘密文件路径，文件内容不贴入命令、日志或仓库。HMAC 文件不得与密码文件共用，也不得使用模型凭据。上线时继续使用现有认证制品门禁。

```dotenv
QUERY_VECTOR_CACHE_ENVIRONMENT=isolated-demo
QUERY_VECTOR_CACHE_PROVIDER=synthetic-https-fixture
QUERY_VECTOR_CACHE_PASSWORD_FILE=<仓库外独立Redis密码文件绝对路径>
QUERY_VECTOR_CACHE_HMAC_FILE=<仓库外独立HMAC秘密文件绝对路径>
```

基础 `.env.example` 显式设了 `QUERY_VECTOR_CACHE_ENABLED=false`；启用overlay时须在独立运行配置改为 `true`，否则只会启动Redis而应用仍走原路径。Compose覆盖文件的启用默认值仅在该变量完全未定义时生效。使用secret/configtree时，不再定义空的 `QUERY_VECTOR_CACHE_REDIS_PASSWORD` 或 `QUERY_VECTOR_CACHE_HMAC_SECRET` 环境变量，以免空值覆盖文件配置。应用实际读取secret的绑定由专项配置测试验证，不依靠 `config --quiet` 推断。

overlay 使用 `maxmemory 256mb`、`allkeys-lfu`、容器内存上限 `512m` 作为验收候选，可通过 `QUERY_VECTOR_CACHE_MEMORY_LIMIT` 覆盖。禁用 AOF/RDB，无数据卷；重启丢缓存符合设计。不备份、不恢复缓存，模型切换不清空整个实例。`maxmemory` 不是进程 RSS 或容器上限；同机 Redis 仍消耗整机内存，需加上连接、分配器、运行时与容器开销。初版384 MiB只做了小条目部署探针；专项Lua批量灌入测出RSS约425.5 MiB后改为512 MiB，并单独验证同量级突发写入未OOM。仍不能视为生产容量签收；Lua脚本单命令内临时过冲也不等同应用逐条SET的常态。

镜像默认 `redis:8-alpine`，可用 `QUERY_VECTOR_CACHE_REDIS_IMAGE` 指定已批准镜像。本轮overlay与专项测试使用本机已有 `docker.1panel.live/library/redis:8-alpine`，专项测试可通过 `-Dquery-cache.test.redis-image=...` 覆盖。目标环境仍需核对镜像来源、实际Redis版本与分配器，不把本机内存测量当作跨版本精确值。

首版 TCP 客户端不直接实现 TLS。仅允许同机受控专网明文；跨主机或不受信网络必须通过受信 TLS sidecar/隧道，应用连本机数字 IPv4，代理校验 Redis 服务端证书并按需要使用双向认证。未配置受信通道时不要跨不可信网络传送密码或向量。

## 当前并发及会话容量核对

仓库原有默认配置为问答并发 `8`、Caffeine 活动会话 `500`，§18 提交不调整它们。验收开始时，工作区已有用户未提交配置将 `application.yaml` 直跑并发调为 `500`、活动会话调为 `10000`；这两项保留在工作区，不纳入缓存提交。该工作区的 `docker-compose.yml` 显式设置并发 `8`，但没有覆盖活动会话配置，`application-compose.yml` 也未覆盖，故用该工作区运行 Compose 时实际继承 **10000**。历史第七周验收说明按当时 `500` 估算；`CustomerConversationProperties` 只校验正数，没有另一个代码回退容量。

这些都不是本轮容量验证的生产建议。验收显式指定配置，不依赖默认值；专项真实HTTP测试采用并发 `2`、会话 `20` 以检查拒绝和回收，具体基准配置与结果见下文。仅正文字符上界从历史候选的 `500 × 4000 × 2 = 4,000,000 B` 到当前配置的 `10000 × 4000 × 2 = 80,000,000 B`（约 76.3 MiB），不含 Caffeine、字符串对象、额度记录和处理中临时副本；Redis 缓存并不迁移这些堆内上下文。

## 观测与收益判定

业务 `embeddingAttempts` 只表示进入向量查询阶段，不能当作真实 HTTP 次数。实际 Embedding 发送在传输边界计数，并与替身收到的请求数交叉验证。`CustomerQueryObservability` 每60秒输出一次聚合快照，计数是进程启动以来的累计值；运行时p50/p95为固定耗时桶的上界，精确分位值由隔离脚本计算。只保留固定计数器与有界耗时统计，不长期保存文本、摘要、键或向量，不提供公开调试接口。首版合并等待恒为 `0`。

固定对照样例为 200 个不同最终文本，各重复 5 次，共 1000 次；种子、顺序、配置、文档状态相同。健康、串行、无到期/淘汰时，应分别得到无缓存 `1000`、空缓存 `200`、热缓存 `0` 次实际 Embedding HTTP；空缓存直接命中 `800`，热缓存直接命中 `1000`。该窗口重复率为 `1 - 200/1000 = 80%`。全唯一对照重复率为 `0%`，另外观察冷/热并发及故障。

报告须保留所有受理、拒绝、错误和超时的分母，并区分向量查询、缓存读、有效直接命中、未命中、损坏、读写故障和实际 HTTP 结果，分别列向量阶段与端到端 p50/p95。Redis 的单条 `MEMORY USAGE`、`used_memory`、RSS、峰值和 `evicted_keys` 独立记录。纯向量8192 B、编码8268 B、键和分配器开销、进程 RSS 不混用。

容量估算应采用实测每条增量及当前基线：`可容纳条数 ≈ (maxmemory - 空实例used_memory - 运行预留) / 实测每条增量`。不能直接用 `256 MiB / 8192 B` 当作可用容量；不同 Redis/分配器/键长与规模有差异，需留出过期字典、连接和碎片余量。

费用按同窗口实际少发送的 Embedding 请求或 token 与供应商单价估算，再减 Redis 增量费用；本轮替身没有真实 token 费用或供应商网络延迟。建议上线评估门槛仍是：代表性流量实际 HTTP 减少至少 20%、热缓存向量阶段明显改善、端到端 p95 不回退超过 5%、错误/拒绝不增加，节省覆盖增量成本或有明确体验收益。均为建议，未取得真实流量和网关证据前不宣称达标。

## 隔离实测与复跑

最终后端完整检查60个套件517项全部通过，0失败、0错误、0跳过，包含新增缓存相关39项。结果来自独立Testcontainers PostgreSQL18/pgvector、认证Redis8、随机回环端口和合成资料。测试设施不可用、失败或跳过的项目保持未完成；Docker不可用不算通过。历史第七周270项、§17后端478项均是历史记录，不作为本轮缓存验收数量。

所有HTTP模型请求发到本地独立HTTPS替身；替身按输入确定地产生2048维有效向量，支持延迟、暂停、错误、接收/完成/断开计数。没有调用真实网关。固定基准文档数为0，响应为 `NO_MATCH`，用于稳定比较向量阶段及原问答端到端本地开销；有文档和Chat的正确性另由专项测试覆盖，不能把空库基准当作真实答案生成性能。

- [x] 缓存键、编码、故障、预算与取消单元测试。
- [x] 独立 Redis/PostgreSQL 与真实 HTTP 模型替身对照、业务保护回归。
- [x] 200×5 基线/空缓存/热缓存及全唯一开销对照。
- [x] TTL、读不续期、损坏、超长、Redis 重启/淘汰、连接/读写失败。
- [x] MEMORY USAGE、used_memory、RSS、峰值、淘汰及规模记录。
- [x] 仓库完整检查。
- [ ] 真实供应商与生产代表流量的成本、延迟、容量验证（本轮范围之外）。

可复跑入口与实测数值以本节最终记录为准。所有隔离资源必须独立命名、使用合成数据；只清理由当轮测试创建的资源，不操作日常数据库或 Redis，不运行 `FLUSHALL`。

| 最终检查 | 通过 | 失败 / 错误 / 跳过 | 证据 |
| --- | ---: | --- | --- |
| 后端完整检查（60套件） | 517 | 0 / 0 / 0 | `target/query-cache-full.log`，7m02s，BUILD SUCCESS |
| 其中：缓存与NIO单元 | 17 | 0 / 0 / 0 | 同轮QueryVectorCacheTests 7、NioRedisVectorTransportTests 10 |
| 其中：客户预算及加载路径 | 7 | 0 / 0 / 0 | 同轮CustomerQueryVectorTests |
| 其中：配置与configtree | 2 | 0 / 0 / 0 | 同轮QueryCacheConfigurationTests |
| 其中：隔离HTTP/Redis/PostgreSQL验收 | 13 | 0 / 0 / 0 | 同轮QueryVectorCacheAcceptanceTests，最终JSON |
| 前端单测 | 100 | 0 / 0 / 0 | `target/query-cache-frontend-test.log` |
| Python认证助手单测 | 4 | 0 / 0 / 0 | `target/query-cache-python-tests.log` |
| 前端TypeScript检查及构建 | 通过 | 不适用 | `target/query-cache-frontend-build.log` |
| 配置静态检查、两个Redis部署探针、git diff --check | 通过 | 无跳过 | 本文部署探针及本轮命令结果 |

39项是517项的子集，不相加。`target/surefire-reports`保留有用户历史真实网关ManualIT XML，本轮按执行日志的套件名单交叉核对XML得到517；盲目求和目录会误得518。**本轮没有执行真实网关ManualIT或加载日常凭据**，没有清理用户历史报告。

### 测试复跑命令

Java21、已缓存依赖（`-o`）和可用本机Docker Linux Engine环境，从仓库根执行。当前测试使用独立容器和随机回环端口，不加载日常`.env`；镜像应来自本机已批准缓存，首次依赖下载需独立准备。不要并行运行多个Maven编译/测试去覆盖同一个target。

```powershell
$env:DOCKER_HOST = 'npipe:////./pipe/dockerDesktopLinuxEngine' # 本机Windows Docker Desktop；其他环境改为实际本机引擎
./mvnw.cmd -o -B -ntp '-Dspring.profiles.active=test' '-Dspring.test.context.cache.maxSize=1' `
  '-Dquery-cache.test.redis-image=docker.1panel.live/library/redis:8-alpine' test
# 定向重跑本轮39项时，在相同命令末尾追加以下 -Dtest 参数：
# -Dtest=QueryVectorCacheTests,NioRedisVectorTransportTests,CustomerQueryVectorTests,QueryCacheConfigurationTests,QueryVectorCacheAcceptanceTests
npm.cmd --prefix frontend test
npm.cmd --prefix frontend run build
python -B -m unittest discover -s scripts/acceptance -p test_week8_auth.py -v
git diff --check
```

本机 `mvnw.cmd` 启动器存在此前记录的 `Cannot index into a null array` 问题，未为缓存任务修改Wrapper。本轮实际用Wrapper已缓存的 **Apache Maven3.10.1** 的 `bin/mvn.cmd` 执行相同参数，依赖仓库仍为本机缓存；不是改用另一版本的系统Maven。`spring.profiles.active=test`及测试明确注入的模型替身配置保证本轮隔离。普通用户可用上述正常Wrapper入口；遇到同一启动器问题时定位其缓存发行版再运行同一参数，勿回退到dev profile。

本轮实际完整检查命令的路径参数化写法为：

```powershell
$cachedMaven = '<本机Wrapper缓存的Apache Maven3.10.1>/bin/mvn.cmd'
& $cachedMaven -o -B -ntp '-Dspring.profiles.active=test' '-Dspring.test.context.cache.maxSize=1' `
  '-Dquery-cache.test.redis-image=docker.1panel.live/library/redis:8-alpine' test
```

### 最终固定样例对照

最终证据：`target/query-cache-acceptance.json`、`target/query-cache-full.log` 中的 `QueryVectorCacheAcceptanceTests`。环境固定：并发许可2、活动会话20、请求预算4s、Redis读/命令/写100/50/100ms、2048维、替身延迟2ms、种子18002048；主基准200个最终文本各5次，固定洗牌顺序，串行请求，空知识库。每组均检查传输边界发送数与替身实际接收数一致。表内p50/p95为完整请求样本的精确顺序统计值，单位ms。

| 场景 | 请求 / 实际HTTP / 直接命中 | 向量p50 / p95 | 端到端p50 / p95 | 业务HTTP结果 |
| --- | --- | --- | --- | --- |
| 缓存关闭 | 1000 / 1000 / 0 | 12.62 / 20.46 | 32.10 / 49.77 | 1000×200，错误/超时/拒绝0 |
| 空缓存，重复率80% | 1000 / 200 / 800 | 7.63 / 32.98 | 25.96 / 55.59 | 1000×200，错误/超时/拒绝0 |
| 已预热重放 | 1000 / 0 / 1000 | 7.15 / 11.30 | 23.79 / 35.77 | 1000×200，错误/超时/拒绝0 |
| 全唯一，缓存关闭 | 200 / 200 / 0 | 13.85 / 19.76 | 31.52 / 45.48 | 200×200，错误/超时/拒绝0 |
| 全唯一，缓存开启 | 200 / 200 / 0 | 28.74 / 37.25 | 46.40 / 64.69 | 200×200，错误/超时/拒绝0 |
| Redis停止，故障回退 | 20 / 20 / 0 | 46.83 / 66.68 | 67.64 / 89.66 | 20×200，错误/超时/拒绝0 |
| 固定Chat，缓存关闭 | 20 / 20 / 0 | 11.17 / 20.47 | 33.16 / 52.60 | 20×200 |
| 固定Chat，已预热 | 20 / 0 / 20 | 7.24 / 12.84 | 28.12 / 49.16 | 20×200 |

**收益判定未通过整体开启门槛。** 主冷缓存实际HTTP少80%，热重放少100%；热向量p95约下降44.8%，端到端p95约下降28.1%。但冷缓存端到端p95比关闭增加约11.7%，超过5%建议上限；全唯一端到端p95增加约42.2%。因此保持默认关闭，不能宣称全面提速。固定Chat20条只证明本地短样本行为，不代表真实Chat模型性能。初始r3轮的延迟与最终轮不同，见存档，不混合取最优值。

同一1000条固定窗口的缓存命中率为空缓存80%、热重放100%；人工构造的80%重复率不代表真实客户流量。按请求计的少发量分别800和1000；若供应商按token计费，应以这些未发送输入的实际token和单价计算，再减专用Redis分摊成本。没有真实token/单价/运维费用数据，本轮不填写虚构费用或生产节省。

### 故障、安全和并发证据

| 场景 | 实测 |
| --- | --- |
| 两主题相同短追问 / 相同最终文本 | 两主题首问+追问共4次HTTP；重复同一最终追问额外0次 |
| 健康冷并发 | 同键2个准入请求=2次HTTP；第3个503；不同键同时进入模型2个，未全局串行化 |
| 健康热并发 | 2个准入请求、2个直接命中、0次HTTP；第3个503 |
| Redis读取暂停 / 写入被ACL拒绝 | 各1条请求各1次HTTP，无单请求二次回退；成功向量仍供问答使用 |
| Redis停止 / 原端口重启 | 20请求=20次HTTP；恢复后冷+热2请求合计1次HTTP |
| 损坏、截断、超长、错版本/维度、非有限数、零向量 | 7次请求各重新加载1次，共7次HTTP；语义错误载荷使用有效校验和，确认实际校验而非仅拒绝校验和 |
| Embedding失败 | 连续2请求各502、各1次HTTP；成功恢复1次加载，下一次直接命中 |
| TTL | 读取后PTTL下降；过期后额外1次HTTP，读取不续期 |
| HTTP超时与取消 | 超时请求504、实际HTTP1次、传输取消1次、替身观察断开1次；迟到结果不缓存，许可可复用 |
| 命中后保护 | 匿名401、角色403、配额429、实例满载503、跨账号会话404，预热后额外Embedding为0 |
| 知识与Chat时效 | 撤回/停用/处理版本变化后不返回旧答案；6次查询只1次Embedding；Chat期间来源变化仍拦截；Chat失败后的有效向量可复用 |
| 会话迟到 | 关闭、替换、过期后均404，旧结果丢弃 |
| 范围排除与无副作用 | 文档上传、重处理、内部queryVector各1次模型，客户缓存读写均0；问答前后工单/消息/历史/建议快照一致 |
| 泄漏检查 | 合成原文、完整键、摘要密钥、Redis密码、Authorization和完整向量均未进入捕获日志；异常响应使用安全固定描述 |

预算耗尽/中断前不发模型、缓存耗尽预算不回退、模型异常不重试、写失败不重发，以及配置空间隔离由客户路径与缓存单元测试补充。实际HTTP“没有放大”的口径是每条请求最多一次；首版没有同键合并，不能把两个冷请求的2次HTTP写成一次。

### 查询向量内存与容量

最终Java编码实测：2048维主体8192 B、完整载荷8268 B、本轮键166 B，`MEMORY USAGE=10435 B/条`。键与载荷原始字节合计8434 B，另有约2001 B的Redis对象及分配器开销；共享字典、过期字典和连接等开销还需由 `used_memory` 增量判断，不能只取单条MEMORY USAGE估算实例总量。

| 实际条数（目标） | used_memory B | RSS B | used_memory峰值 B | 淘汰数 |
| --- | ---: | ---: | ---: | ---: |
| 1 | 1,629,312 | 23,199,744 | 1,629,656 | 0 |
| 200（主基准之后） | 3,693,168 | 24,772,608 | 3,693,512 | 0 |
| 501 | 6,985,824 | 28,573,696 | 6,986,168 | 0 |
| 2001 | 22,735,952 | 44,433,408 | 22,736,296 | 0 |
| 10001 | 106,755,352 | 129,236,992 | 106,911,784 | 0 |
| 25404（目标40001） | 268,427,104 | 446,169,088 | 421,391,632 | 14,597 |

各规模相同8268 B的真实编码值与等长键，并为每条设置过期。10000条增量约10,513 B/条（10.27 KiB）；256 MiB限制下本轮稳定约2.54万条后淘汰，不等于3.28万条纯向量理论除法。候选运行目标可先保守控制在约2万条量级，留出实例、TTL字典、连接与碎片余量，再按实际键长、流量及RSS调整。

最后一组以Lua批量灌入，单条命令执行期间 `used_memory` 可暂超maxmemory，返回后再淘汰，RSS不会立即回落。425.5 MiB RSS和约401.9 MiB used峰值不能按256 MiB硬界解释，也不是应用逐条SET常态。初版384 MiB容器未覆盖该压力，改为512 MiB候选并单独验证如下；Java专项实例没有施加该512 MiB容器上限，二者证据分开。

### 调整记录（失败轮次保留）

- `target/query-cache-acceptance.log`：早期8项均失败，日志记录 `NioRedisVectorTransport$Connection` 缺失类错误。并行编译覆盖共享target导致运行期类不完整；后续串行完成编译后再运行验收，不把该轮当业务或性能通过。
- `target/query-cache-targeted.log`：早期18项中1项失败，HTTP工厂构造阶段已经读取mock配置，旧“零交互”断言把配置读取误计为发送；改为精确验证没有 `sendAsync`。该轮计17通过、1失败，0错误/跳过。首次本地NIO/JCE加载另通过启用时本地初始化避免落入首请求预算。
- `target/query-cache-acceptance-r2.log`：10项，3失败、0错误/跳过；其中50/20/20ms候选在Windows Docker等待抖动下冷缓存实际HTTP202，未达200次，改为100/50/100ms。Redis重启与容量夹具另有失败，未隐去。
- `target/query-cache-acceptance-r3.log`：11项，2失败、0错误/跳过；固定样例逻辑达到1000/200/0，失败仍包括重启后Docker发布端口变化造成应用连接旧地址、容量夹具种子值丢失/淘汰观测时序。修正隔离夹具后复跑，最终以新日志为准，不能把r3整轮写成通过。其性能数据存档于 `target/query-cache-acceptance-r3.json`。

以上轮次有重叠，不相加。调参及夹具修复不改变首版“缓存故障每请求最多一次模型”的边界；最终对照仍需同时检查实际HTTP与替身接收数。

### 可选Compose部署探针（已实测）

2026-12-05，项目 `qe-overlay-20261205-9187` 只启动overlay的专用Redis，未启动应用或PostgreSQL。用独立临时配置与合成secret文件，验证 `config --quiet`，再由Redis容器内读取secret完成认证。没有输出真实秘密或访问日常实例。证据为本地 `target/query-cache-compose-config-check/overlay-results.json`。

| 检查 | 结果 |
| --- | --- |
| 匿名PING / 认证PING | `NOAUTH` / `PONG` |
| 原子SET PX / GET / PTTL | `OK` / 合成值一致 / 10秒TTL观察到9996ms |
| maxmemory / policy | `268435456` / `allkeys-lfu` |
| AOF / RDB save | `no` / 空 |
| 宿主端口 / 专网 | 无映射 / `internal=true`、`172.30.18.2` |
| 容器内存上限 | `402653184 B`（384 MiB） |
| 无持久化重建 | 重建前EXISTS=1；容器ID变化，重建后EXISTS=0、DBSIZE=0、认证PING有效 |
| 清理 | 只移除该项目容器和网络，无卷删除 |

该探针验证的是调整容器限额前的384 MiB版本，未以它宣称512 MiB满载、Spring configtree或完整应用部署验收通过。其单个小键的 `used_memory=902464 B`、`RSS=10092544 B`、峰值902808 B是旁证，不是查询向量容量测量；代表性向量与规模测量另列。

### 512 MiB容器压力补验（已实测）

针对384 MiB不足以覆盖上述峰值的问题，本轮另建项目 `qe-overlay-pressure-20261205-9187`，只启动512 MiB上限的overlay Redis，无应用或数据库。单条Lua写入40001条166 B合成键、8268 B等长字节值，TTL一小时；这是容量专用数据，不声称其通过Java向量编码校验。该量级与Java专项最后一组相同，未增加生产路径的Lua命令。

| 检查 | 结果 |
| --- | --- |
| 容器上限 / Redis maxmemory | 536,870,912 B / 268,435,456 B |
| 单条MEMORY USAGE | 10,435 B |
| 峰值与早期RSS观察 | used峰值420,490,296 B；早期RSS433,717,248 B |
| 淘汰稳定后 | 25,482条；used268,431,032 B；RSS379,936,768 B；淘汰14,519条 |
| cgroup `memory.peak` | 430,772,224 B（约410.8 MiB） |
| cgroup事件 | high/max/oom/oom_kill/oom_group_kill均0 |
| Docker运行结果 | `OOMKilled=false`、RestartCount=0、PING有效 |
| 清理 | 仅该项目容器和网络已移除，无卷删除 |

早期Redis命令与cgroup/进程RSS快照并非同时采样，指标口径也不同，不将其拼成同一瞬间。证据为 `target/query-cache-compose-config-check/pressure-512-results.json`、`pressure-512-raw.log`。这验证本机该次突发在512 MiB下完成且无OOM，不能建立生产RSS硬界或取代真实负载、连接数与长期碎片测试。

独立复跑容量探针时，先按上文准备合成secret与隔离配置文件。下面只起Redis，不起应用/数据库；项目名每轮新建，结束仅移除本轮容器和网络。再次读取INFO时应确认淘汰已稳定，不能把脚本刚返回时的过冲当作稳定容量。

```powershell
$pressureProject = 'qe-pressure-' + [guid]::NewGuid().ToString('N')
$pressureArgs = @('--env-file', $cacheEnvFile, '-p', $pressureProject,
    '-f', 'docker-compose.yml', '-f', 'docker-compose.query-cache.yml', '--profile', 'query-cache')
$pressureProbe = @'
export REDISCLI_AUTH="$(cat /run/secrets/query-cache-password)"
redis-cli EVAL "local v=string.rep('x',8268); for i=0,40000 do redis.call('SET',string.rep('p',156)..string.format('%010d',i),v,'EX',3600) end return 1" 0
redis-cli INFO memory
redis-cli INFO stats
redis-cli DBSIZE
cat /sys/fs/cgroup/memory.peak
cat /sys/fs/cgroup/memory.events
'@
try {
    docker compose @pressureArgs config --quiet
    if ($LASTEXITCODE -ne 0) { throw '配置验证失败，停止探针。' }
    docker compose @pressureArgs up -d --wait query-cache
    if ($LASTEXITCODE -ne 0) { throw '独立Redis启动失败。' }
    docker compose @pressureArgs exec -T query-cache sh -ec $pressureProbe
    if ($LASTEXITCODE -ne 0) { throw '容量探针失败；保留脱敏错误。' }
    # 另查该新项目容器的State.OOMKilled/RestartCount，不输出全部inspect。
} finally {
    docker compose @pressureArgs down # 只清本轮新项目，不加-v。
}
```

## 修改文件与入口

本轮未将用户原有第六周脚本/完成记录改动计为缓存实现。下表为缓存相关改动，旧工作区修改保留。

| 文件 | 关键入口或职责 |
| --- | --- |
| [KnowledgeEmbeddings.java](../src/main/java/com/zhishu/support/knowledge/embedding/KnowledgeEmbeddings.java) | `customerQueryVector(String, Supplier<Duration>)`集中读/单次加载/写/预算检查；向量统一校验与字面量转换 |
| [KnowledgeRetrievalService.java](../src/main/java/com/zhishu/support/knowledge/KnowledgeRetrievalService.java) | 将剩余预算供应器传入客户向量路径，召回SQL仍用同一预算 |
| [KnowledgeEmbeddingClient.java](../src/main/java/com/zhishu/support/knowledge/embedding/KnowledgeEmbeddingClient.java)、[HttpKnowledgeEmbeddingClient.java](../src/main/java/com/zhishu/support/knowledge/embedding/HttpKnowledgeEmbeddingClient.java) | 命中前检查真实模型配置可用性；HTTP发送和结果计数 |
| [ModelHttpExchange.java](../src/main/java/com/zhishu/support/common/http/ModelHttpExchange.java) | `sendAsync`边界回调计数；原底层HTTP取消语义保留 |
| [cache包](../src/main/java/com/zhishu/support/knowledge/embedding/cache) | `QueryVectorCache`、`QueryVectorCacheProperties`、`QueryVectorIdentity`、`QueryVectorCodec`、`VectorValidation`、`NioRedisVectorTransport`与`RedisVectorTransport`接口 |
| [CustomerAssistantService.java](../src/main/java/com/zhishu/support/assistant/CustomerAssistantService.java) | 原准入与退出位置记录受理和最终结果，不改变许可生命周期 |
| [CustomerAssistantMetrics.java](../src/main/java/com/zhishu/support/assistant/CustomerAssistantMetrics.java)、[CustomerVectorMetrics.java](../src/main/java/com/zhishu/support/knowledge/embedding/CustomerVectorMetrics.java)、[CustomerQueryObservability.java](../src/main/java/com/zhishu/support/assistant/CustomerQueryObservability.java)、[BoundedLatency.java](../src/main/java/com/zhishu/support/common/metrics/BoundedLatency.java) | 固定计数、耗时桶及每分钟安全聚合日志 |
| [application.yaml](../src/main/resources/application.yaml)、[.env.example](../.env.example)、[可选Compose](../docker-compose.query-cache.yml) | 关闭默认、参数、secret/configtree、专用Redis内部网络与容量候选 |
| [CustomerQueryVectorTests.java](../src/test/java/com/zhishu/support/knowledge/embedding/CustomerQueryVectorTests.java)、[QueryCacheConfigurationTests.java](../src/test/java/com/zhishu/support/knowledge/embedding/QueryCacheConfigurationTests.java) | 客户剩余预算/中断/不重试/非客户隔离；禁用无秘密/Redis与configtree绑定 |
| [QueryVectorCacheTests.java](../src/test/java/com/zhishu/support/knowledge/embedding/cache/QueryVectorCacheTests.java)、[NioRedisVectorTransportTests.java](../src/test/java/com/zhishu/support/knowledge/embedding/cache/NioRedisVectorTransportTests.java) | 键空间、编解码、故障与有界RESP/NIO资源读取 |
| [QueryVectorCacheAcceptanceTests.java](../src/test/java/com/zhishu/support/assistant/QueryVectorCacheAcceptanceTests.java)、[QueryEmbeddingHttpStub.java](../src/test/java/com/zhishu/support/knowledge/embedding/QueryEmbeddingHttpStub.java) | 13项隔离实库/Redis/HTTP验收、按输入变化向量、性能和内存报告 |
| [开发计划§18](开发计划.md#18-redis-查询向量缓存首版实施)、[项目设计](项目设计文档.md#621-可选客户查询向量缓存18)、[调用保护](第七周客户问答调用保护.md)、[部署手册](部署与恢复手册.md)、[README](../README.md)及本记录 | 首版范围、版本兼容、配置差异、回退及证据 |
