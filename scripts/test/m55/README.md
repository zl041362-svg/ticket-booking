# M5.5 后端与回归 · 复跑入口

放置位置：仓库 `scripts/test/m55/`，与本目录的 `Invoke-M55Http.ps1`、`Verify-M55Http.mjs`、`Invoke-M55Regression.ps1` 放在一起（三个文件 + 本 README）。均为 PowerShell 5.1 可执行，调用方式：

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File <脚本> [参数]
```

## 输出位置

- 默认输出根：`<RepoRoot>\草稿\M5.5\复跑`。
  - HTTP：`http-<时间戳>\`（`data\`、`logs\`、`media\`、`evidence.json`）。
  - 回归：`regression-<时间戳>\`（`data\`、`logs\full-regression.log`、`summary.json`）。
- 可用 `-RunRoot <绝对或相对路径>` 覆盖；脚本拒绝把 `-RunRoot` 设为脚本所在目录本身。
- 脚本目录内不生成 MySQL 数据、日志或证据；MySQL 数据只在 `-RunRoot` 下的 `data\`。
- `-RepoRoot` 默认取脚本位置的上一级仓库根（`<仓库>\scripts\test\m55` → `<仓库>`）；脚本不在仓库里时需显式传 `-RepoRoot` 或 `-RunRoot`。

## 真实 HTTP 核销与库对账

```powershell
.\scripts\test\m55\Invoke-M55Http.ps1 -JarPath .\草稿\server-build\ticket-booking-server-0.1.0-SNAPSHOT.jar
```

- 自选空闲回环端口（MySQL 33611–33630、HTTP 18111–18130，可用 `-MySqlPort`/`-HttpPort` 指定），自建空库实例、启动后端、跑 `Verify-M55Http.mjs`、结束后关闭两者。
- 默认要求 74 项全过（含预检 `ordinal`/`ticketCount`）；`-BaselineOk` 只用于脚本自检，会跳过 3 项 M5.5 字段断言。
- 证据中票码只保留前 3 后 4 位，口令/令牌为 `***`。

## 回归（全量或定向）

```powershell
# 全量：109 既有 + 8 新增，预期 117 项、18 个类、0 失败/错误/跳过
.\scripts\test\m55\Invoke-M55Regression.ps1

# 定向：只跑新增类 8 项
.\scripts\test\m55\Invoke-M55Regression.ps1 -TestClass M55RedemptionPreviewIntegrationTest
```

- 运行前必须确认 3306 空闲；脚本只接受空闲端口，自己新建空 MySQL 实例并独占，结束时 `mysqladmin shutdown`。不接管、不连接已有开发/演示/真实库。
- 创建 `ticket_booking_test`、`ticket_booking_m31`、`ticketm41`＋12 位小写十六进制三个空库，随机口令账号仅授权这三个库。
- 全量前把 `M55RedemptionPreviewIntegrationTest.java` 放到 `server/src/test/java/cn/edu/sunshine/ticketbooking/order/`。

## 换机 / 工具路径

参数默认沿用本机当前路径，换机时显式传参即可：

| 参数 | 用于 | 本机默认 | 换机说明 |
| --- | --- | --- | --- |
| `-MySqlBin` | 两个入口 | `C:\Users\lz\AppData\Local\TicketBooking\mysql84\mysql-8.4.13-winx64\bin` | 指向含 `mysqld.exe`、`mysql.exe`、`mysqladmin.exe` 的 MySQL 8.4 bin 目录 |
| `-JavaHome` | HTTP 入口 | `C:\AboutPATH\jdk-17` | 指向 JDK 17（用 `bin\java.exe` 启动后端 JAR） |
| `-Mvn17` | 回归入口 | `C:\AboutPATH\java-tools\mvn17.cmd` | 指向会切到 JDK 17 的 Maven 命令；其他机器可用 `mvn.cmd` 并在调用前把 `JAVA_HOME` 设为 JDK 17；Maven 本地仓库由该 Maven 的 `settings.xml` 决定 |
| `-VerifyScript` | HTTP 入口 | 脚本同目录 `Verify-M55Http.mjs` | 放在别处时显式指定 |
| `node` | HTTP 入口 | PATH 上的 `node.exe`（本机 Node 24） | 确保 PATH 有 Node（`fetch` 需要 Node 18+） |
| `-RepoRoot` / `-RunRoot` | 两个入口 | 由脚本位置推导 / `<RepoRoot>\草稿\M5.5\复跑` | 脚本不在仓库 `scripts\test\m55` 时至少传其中之一 |

其他：JDK 17、Maven 3.9、MySQL 8.4、Node 18+；PowerShell 5.1 或 7 均可执行（本机只验证了 5.1）。两个 `.ps1` 以 **UTF-8 带 BOM** 保存，保证 Windows PowerShell 5.1 正确读取默认路径中的中文（`草稿\M5.5\复跑`）；编辑时请保留 BOM，否则默认路径会乱码。
