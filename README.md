# 知枢智能服务

售后工单与知识库后端：Spring Boot、Java 21、PostgreSQL 18／pgvector，提供 JWT 认证、工单流转、知识检索与可追溯的 AI 回复建议。

## 本机开发（数据库容器，应用在宿主机）

1. 准备 JDK 21、Maven（或项目 Maven Wrapper）与 Docker Compose。首次使用时将 `.env.example` 复制为未跟踪的 `.env`，在本机填好 `DB_PASSWORD` 与至少 32 字节的随机 `JWT_SECRET`。**不要覆盖已有 `.env`。** 需要新建初始管理员时，临时开启 `ADMIN_INIT_ENABLED` 并设置其用户名和密码；管理员创建后可关闭开关，不会重置既有账号。
2. 若本机 PostgreSQL 已经运行，继续使用，不要为运行本步骤而重建日常容器。需要新建时，仅启动数据库：`docker compose up -d postgres`。默认项目仍为 `zhishu-support`，数据卷仍为 `zhishu-support_zhishu-pg18-data`；若你的现有项目名、卷或端口不同，先核对，不要误指到新库或执行 `down -v`。
3. 运行 `./mvnw spring-boot:run`（Windows：`./mvnw.cmd spring-boot:run`）或在 IDE 运行主类。默认 `dev` profile 从本机 `.env` 读取配置，连接 `localhost:${DB_PORT}`；`DB_URL` 仍可覆盖本机 JDBC 地址。健康接口 `/api/health`，Swagger UI `/swagger-ui/index.html`。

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
