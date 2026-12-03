# 知枢智能服务

售后工单与知识库后端：Spring Boot、Java 21、PostgreSQL 18／pgvector，提供 JWT 认证、工单流转、知识检索与可追溯的 AI 回复建议。

## 本机开发（数据库容器，应用在宿主机）

1. 准备 JDK 21、Maven（或项目 Maven Wrapper）与 Docker Compose。首次使用时将 `.env.example` 复制为未跟踪的 `.env`，在本机填好 `DB_PASSWORD` 与至少 32 字节的随机 `JWT_SECRET`。**不要覆盖已有 `.env`。** 需要新建初始管理员时，临时开启 `ADMIN_INIT_ENABLED` 并设置其用户名和密码；管理员创建后可关闭开关，不会重置既有账号。
2. 若本机 PostgreSQL 已经运行，继续使用，不要为运行本步骤而重建日常容器。需要新建时，仅启动数据库：`docker compose up -d postgres`。默认项目仍为 `zhishu-support`，数据卷仍为 `zhishu-support_zhishu-pg18-data`；若你的现有项目名、卷或端口不同，先核对，不要误指到新库或执行 `down -v`。
3. 运行 `./mvnw spring-boot:run`（Windows：`./mvnw.cmd spring-boot:run`）或在 IDE 运行主类。默认 `dev` profile 从本机 `.env` 读取配置，连接 `localhost:${DB_PORT}`；`DB_URL` 仍可覆盖本机 JDBC 地址。健康接口 `/api/health`，Swagger UI `/swagger-ui/index.html`。

## 在线客服前端

第八周完整复验使用独立演示端口 5185。两条业务链路、验收账号、样例文档正文及自动化命令见[第八周完整浏览器复验](#第八周完整浏览器复验)。

后端按上节启动。另开 PowerShell，使用 Node.js 22.12+ 或 24，在项目根目录执行以下命令。

```powershell
cd frontend
npm.cmd ci
npm.cmd run dev
```

打开 http://127.0.0.1:5173 。Vite 将浏览器的相对路径 `/api` 代理到 `http://127.0.0.1:8080`。后端端口不同时，在启动 Vite 的终端设置 `$env:API_PROXY_TARGET`。构建命令为 `npm.cmd run build`，包含 TypeScript 检查。

登录成功后，当前标签页的 `sessionStorage` 只保存访问令牌。同一标签页刷新时，前端先通过 `GET /api/users/me` 核对身份和最新角色，再回到有权访问的原页面。工单详情和正式消息会重新读取。连接暂时失败时，点击「无法连接，点击重试」即可在原地址重试。退出或令牌失效后需重新登录。问答记录和未提交草稿仅保存在内存中，刷新草稿页会回到「我的工单」。

### 复用本机已验收的演示环境

演示项目名为 `zhishu-week8`，数据库端口 `15438`，后端端口 `18081`，前端端口 `5173`。服务已运行时可直接打开登录页。演示客户为 `week8_demo`。在项目根目录通过以下 PowerShell 命令把密码复制到剪贴板，粘贴至登录表单。凭据文件由本机当前 Windows 用户加密保存于忽略目录。

```powershell
(Import-Clixml .\target\week8-demo\browser-account.xml).GetNetworkCredential().Password | Set-Clipboard
```

需要重启这个演示后端时，在项目根目录执行以下命令。开发配置继续从本机 `.env` 读取数据库凭据、JWT、Embedding 和客户 Chat 网关配置。

```powershell
$env:DB_PORT = '15438'
docker compose -p zhishu-week8 up -d --wait postgres
$demoDbName = (Get-Content -Raw .env | ConvertFrom-StringData).DB_NAME
$env:DB_URL = "jdbc:postgresql://127.0.0.1:15438/$demoDbName"
$env:SERVER_ADDRESS = '127.0.0.1'
$env:SERVER_PORT = '18081'
$env:TICKET_AI_SUGGESTIONS_MIN_SCORE = '0.68'
$env:KNOWLEDGE_STORAGE_ROOT = 'target/week8-demo/uploads'
.\mvnw.cmd spring-boot:run
```

工单建议的项目默认阈值为 `0.68`，本演示也显式使用 `0.68`。若要比较旧本地配置的宽松阈值，可在启动演示后端前仅在当前 PowerShell 设置 `$env:TICKET_AI_SUGGESTIONS_MIN_SCORE = '0.5'`。重新启动后用建议响应中的 `threshold` 核对实际值。客户问答独立使用 `CUSTOMER_ASSISTANT_MIN_SCORE`。

另开终端，在项目根目录执行以下命令启动指向演示后端的前端。

```powershell
$env:API_PROXY_TARGET = 'http://127.0.0.1:18081'
cd frontend
npm.cmd ci
npm.cmd run dev
```

### 浏览器复验

1. 输入客户账号和密码。顶栏显示「在线客服」和本人用户名。用客服或管理员账号登录时，分别可看到「我的待办」和「工单管理」。
2. 提问「演示账户重置密码时应填哪个演示校验码？」。答案包含 `ZS-DEMO-17`，出处为「演示账户指南.md」，标题路径为「演示账户指南 / 密码重置」。
3. 在同一页面追问「那要等多久？」。答案为 17 分钟，并附指南出处。可选择任一轮的原问题。浏览器开发者工具的 Network 面板中，首问请求体只有 `question`，追问还带有首问响应的 `conversationId`。
4. 点击「结束会话」，检查 DELETE 返回 204，问题和答复清空。新问「如何给番茄苗施肥？」应返回 `200 NO_MATCH`，页面显示资料不足提示。可再次结束会话或退出。

换到新的演示库时，先以管理员身份通过 Swagger 的 `POST /api/users` 创建客户，用 `PUT /api/users/{id}/roles` 设置其他演示角色。管理员调用 `POST /api/knowledge/documents` 上传经审核的测试指南（multipart 字段 `file`），从 `GET /api/knowledge/documents?page=1&size=20` 找到该文档，在 `READY` 状态取实际 `processingVersion`，再向 `PUT /api/knowledge/documents/{id}/visibility` 提交 `published: true` 和该版本。本轮指南在「密码重置」标题下写明演示校验码和 17 分钟的生效时间。已有上述已发布指南的环境直接使用该指南。

### 客户提交工单

1. 用演示客户登录，在「我的工单」记下总数。转到「在线客服」，先问「如何给番茄苗施肥？」，再问另一问题。在较早的无匹配轮次旁点击「提交工单」，核对预填的原文。编辑描述并返回可看到原对话，列表数量保持原值。再打开同一轮可继续编辑。
2. 填写产品、分类、标题和描述，选择优先级。选「其他」时填写自定义名称。点击「确认提交」后会打开详情，核对工单编号、描述、「待分配」及正式消息区。回到列表，数量增加一张。
3. 登录后也可直接打开「我的工单」→「新建工单」。新表单描述为空，自行填写并确认，可按列表中的标题重新打开详情。
4. 看见「提交结果待核对」时点击「查看我的工单」。按标题和创建时间查看候选，进入详情比对描述，吻合时点击「确认是这张，使用已有工单」。查不到时先刷新列表，核对后可选「已核对未找到，返回表单」，再次点击「确认提交」才会发送。后端没有幂等键，客户再次确认可能另外创建一张工单。草稿仅保存在当前登录页面内存中。

**复跑丢回执场景**　下列命令使用 Python Playwright 和 Chromium，针对独立演示库。每次运行实际新增一张演示工单；脚本等后台返回 201 后截断浏览器回执，再从列表核对该单并检查 POST 次数。

```powershell
$credential = Import-Clixml .\target\week8-demo\browser-account.xml
$env:WEEK8_CUSTOMER_USERNAME = $credential.UserName
$env:WEEK8_CUSTOMER_PASSWORD = $credential.GetNetworkCredential().Password
try {
    python scripts/acceptance/week8_ticket_receipt.py
} finally {
    Remove-Item Env:WEEK8_CUSTOMER_PASSWORD
}
```

### 三角色手写回复演示

在本机演示环境打开 http://127.0.0.1:5173 ，可用三个独立浏览器会话分别登录。演示客户为 `week8_demo`，管理员为 `admin`，客服为 `week8_agent`。本演示库中启用客服的 ID 为 `3`；其他环境可用客服登录后的 `GET /api/users/me` 核对 ID、角色和启用状态。

1. 客户在「在线客服」问「如何给番茄苗施肥？」，在无匹配轮次旁点击「提交工单」，填入产品、分类和标题，确认提交并记下工单编号。
2. 管理员在「工单管理」找到该编号，在待分配行点击「指派」。名单按未关闭工单数、客服 ID 升序排列，已解决的工单仍计入。滚动或用方向键选择 `week8_agent`（本演示库 ID 3），点击「确认指派」。当前行显示「待处理」及负责人。打开另一行可看到更新后的数量。详情页的「指派」使用同一份名单。
3. 客服在「我的待办」刷新列表，按编号进入详情，点击「开始处理」。在「手写回复」中输入正式正文，点击「发送回复」，核对消息和「待客户确认」状态。
4. 原客户从「我的工单」重新打开该单，在「正式消息」阅读正文，点击「确认解决」，核对「已解决」。若仍需说明，可在待确认时填写「补充说明」并发送，客服可在「处理中」再次回复。

已完成的浏览器演示为 `TK-20261203-0005`。第 2 步的 `TK-20261203-0001` 另走过客户补充、客服再次回复及确认。两张均可用原客户账号打开查阅。

本机复跑使用 Python Playwright 和 Chromium。以下命令从现有本机配置加载三个账号，每次运行都会新建并解决一张演示工单。

```powershell
$customer = Import-Clixml .\target\week8-demo\browser-account.xml
$agent = Import-Clixml .\target\week8-demo\agent.xml
$settings = Get-Content -Raw .env | ConvertFrom-StringData
$env:WEEK8_CUSTOMER_USERNAME = $customer.UserName
$env:WEEK8_CUSTOMER_PASSWORD = $customer.GetNetworkCredential().Password
$env:WEEK8_AGENT_USERNAME = $agent.UserName
$env:WEEK8_AGENT_PASSWORD = $agent.GetNetworkCredential().Password
$env:WEEK8_ADMIN_USERNAME = $settings.ADMIN_INIT_USERNAME
$env:WEEK8_ADMIN_PASSWORD = $settings.ADMIN_INIT_PASSWORD
try {
    python scripts/acceptance/week8_three_roles.py
} finally {
    Remove-Item Env:WEEK8_CUSTOMER_PASSWORD, Env:WEEK8_AGENT_PASSWORD, Env:WEEK8_ADMIN_PASSWORD
}
```

## 第八周完整浏览器复验

**启动与账号**　在项目根目录按上文「复用本机已验收的演示环境」启动项目 `zhishu-week8` 的 PostgreSQL（15438）和后端（18081）。本机已运行的实例可直接使用。新环境需按 `.env.example` 配置数据库、JWT、2048 维知识 Embedding 网关，以及客户问答和工单建议各自的 Chat endpoint、model、API key。另开 PowerShell 启动前端，固定端口可以避免连到其他开发库。

```powershell
$env:API_PROXY_TARGET = 'http://127.0.0.1:18081'
cd frontend
npm.cmd ci
npm.cmd run dev -- --host 127.0.0.1 --port 5185 --strictPort
```

打开 http://127.0.0.1:5185 。客户、管理员和客服分别使用独立浏览器会话。本机演示库账号为 `week8_demo`（客户）、`admin`（管理员）、`week8_agent`（客服 ID 3）。新库用初始化管理员登录，在 Swagger 通过 `POST /api/users` 创建客户和客服账号，再通过 `PUT /api/users/{id}/roles` 将客服账号设为 `{"roles":["AGENT"]}`。第二客户使用独立的 CUSTOMER 账号。自动验收临时创建第二客户，检查其 CUSTOMER 和 AGENT 多角色导航，最后停用该账号。

**链路一 · 发布、追问与撤回**

1. 管理员打开「知识文档」。本机已有仅内部可见的《蓝鹭样片归柜指南-1203-192505.md》，可在该行重新审核后发布。要从上传复验，新建 UTF-8 Markdown 文件，以「蓝鹭样片归柜指南」「封签与复核」作为一级、二级标题；正文写「蓝鹭样片归柜使用封签码 BL-072。归柜后等待 23 分钟再复核。」每次新样本使用独特封签码和文件名。
2. 选择文件，点击「上传」。核对聚焦行的文件名、READY、处理版本、仅内部。再上传完全相同的文件，看到重复提示后点「查看已有记录」。在该行点「发布」，核对审核版本（新文档可以是 0）并点「确认发布」。
3. 客户在「在线客服」问「蓝鹭样片归柜时要使用哪个封签码？」，核对答案和文档出处。在同一会话追问「那蓝鹭样片归柜后，等多少分钟再复核？」。保持此对话打开。
4. 管理员在该行点「撤回」，客户在原会话重问首问。检查最后一轮响应的 `sources`：该指南应消失；没有其他依据时为 `NO_MATCH` 和空数组。前两轮仍显示原出处。点击「结束会话」。

**链路二 · 从无匹配到客户确认**

1. 本机已有《客服内部手册-月结对账单.md》。先由管理员核对该文件为 READY、仅内部。在新库可用「月结对账单客服手册 / 归档处理与下载」两级标题，正文写「月结对账单显示『归档处理中』时，12 分钟后进入账务中心的月结对账单，点击刷新归档状态；状态变为归档完成后即可下载。」上传后保持仅内部。验收数据中，客户可见资料没有这个问题的答案。
2. 客户问「月结对账单显示『归档处理中』时，多久可以下载？在哪里刷新归档状态？」。在无匹配轮点「提交工单」，核对预填原文。可先返回检查对话，再填产品、分类「使用咨询」、标题「月结对账单归档处理与下载」。点「确认提交」，记下工单编号。
3. 管理员在「工单管理」找到该编号，行内点「指派」，选负责客服并确认。客服在「我的待办」打开该单，点「开始处理」「生成建议」，核对手册名、标题路径和摘录，点「使用建议」。这时客户在详情点「刷新状态和消息」，应仍为处理中、无正式回复。
4. 客服改写一句，点「发送回复」。客户刷新，核对正式正文，点「确认解决」。用第二客户在另一个窗口直接打开原工单的完整链接，登录后应提示工单不存在或不可见，并清空详情和消息。

**自动复验**　在项目根目录使用 Python Playwright、Chromium、Requests 和 ReportLab。在上文「三角色手写回复演示」的 PowerShell 代码中保留六个 `WEEK8_*_USERNAME/PASSWORD` 环境变量的读取与清理，将 `try` 内的运行命令替换为下面两行。首次安装可运行 `python -m pip install playwright requests reportlab` 和 `python -m playwright install chromium`。

```powershell
$env:WEEK8_FRONTEND_URL = 'http://127.0.0.1:5185'
python scripts/acceptance/week8_final.py
```

脚本在隔离库新增文档、超时转人工工单和已解决工单；在新上传的指南上触发重处理和审核版本冲突，结束时该指南为仅内部。可分别传 `guide`、`errors`、`ticket`、`formats` 复跑一组。截图输出在 `target/week8-demo/final/`。实际复验结果、测试证据及限制见[第八周第 5 步验收记录](docs/前端开发计划.md#第八周第-5-步验收记录)。

## 以 Compose 运行数据库和应用

建议用新的项目名、独立端口和 `.env` 文件验证。示例为 PowerShell；`$envFile` 指向一个位于仓库外、访问受限的运行配置文件，先按 `.env.example` 填好 `DB_PASSWORD`、`JWT_SECRET`，并配置不冲突的 `DB_PORT` 和 `APP_PORT`。不要使用日常库或生产库验证。

```powershell
.\mvnw.cmd -B -ntp -DskipTests package
$envFile = '<独立运行配置文件的绝对路径>'
$composeArgs = @('--env-file', $envFile, '-p', 'zhishu-local-demo', '--profile', 'app')
docker compose @composeArgs config --quiet
docker compose @composeArgs up -d --build --wait --wait-timeout 120
docker compose @composeArgs ps
```

- `-DskipTests package` 只打包，不代表回归测试通过。Dockerfile 只接收打包后的 JAR；构建上下文不包括 `.env`、上传、日志或备份。运行容器使用 Java 21 和非 root 用户。
- 默认不启用 `app` profile，保持仅启动数据库的本机开发方式。容器应用使用独立 `compose` Spring profile，经服务名 `postgres:5432` 连接，不读取本机 `DB_URL` 或打包 `.env`。数据库和应用端口默认只绑定回环地址。应用启动前等待数据库就绪，启动时由 Flyway 迁移；Compose 同时检查 PostgreSQL `pg_isready` 与应用 `/api/health`。验证迁移要另查 Flyway 版本，不能仅凭 `/api/health`。
- PostgreSQL 18 数据在项目范围的 `zhishu-pg18-data` 卷（容器内 `/var/lib/postgresql`），上传在独立的 `zhishu-uploads` 卷（`/data/uploads`）。正常停机用 `docker compose @composeArgs stop`；可用 `up -d --force-recreate --wait` 保卷重建，**不要**加 `down -v`，也不要改变项目名后误以为仍使用原卷。
- 数据库凭据、JWT 和模型配置仅在运行时注入。模型访问须显式配置凭据，Chat 使用完整 HTTPS API 地址；没有真实供应商凭据时可使用隔离验收脚本中的离线 HTTPS 替身。宿主机 Docker 管理员仍可看到容器环境，正式部署须使用受管凭据与受限运行环境。

备份、恢复、V10 的升级前检查和隔离验收命令见[部署与恢复手册](docs/部署与恢复手册.md)。隔离验收不代表已正式上线。
