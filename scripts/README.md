# 验收脚本说明

项目根目录下的 `scripts/` 提供环境检查、本地启动、小程序编译和一条统一验收入口；具体实现和专项测试放在 `scripts/internal/`。下文命令均在项目根目录执行，默认使用 Windows PowerShell 7（`pwsh -NoProfile -File .\scripts\<脚本>`）。所需工具：JDK 17、Maven 3.9、MySQL 8.4、Node 20.19+/22.12+、npm；微信端另需微信开发者工具。工具路径和数据库凭据通过环境变量或 `scripts/internal/Local-Environment.ps1` 解析，变量列表见[交付说明第 4 节](../docs/交付说明.md#4-数据库与配置)。

## 公开入口

| 脚本 | 作用 | 主要参数 | 输出 |
| --- | --- | --- | --- |
| `Test-Environment.ps1` | 检查 JDK 17、Maven、MySQL 客户端、Node、npm；可选检查微信开发者工具 CLI | `-WeChatPreview` | 终端输出，失败抛错 |
| `Start-Local.ps1` | 用 Maven 启动后端 | `-Profile dev\|test\|demo`、`-Port`（默认 8080）、`-LanAddress`、`-AdminCredentialFile` | 后端进程；Maven 产物在 `草稿/` |
| `Build-WeChat.ps1` | 按锁文件安装或复用依赖，编译 `mp-weixin` | `-AppId`、`-ApiOrigin`、`-PassThru` | `草稿/weixing-build/runs/<批次>/mp-weixin` |
| `Verify-Delivery.ps1` | 统一验收（环境、后端、构建、页面逻辑） | 见下节 | `草稿/verify/<时间戳>/` |

`Test-Environment.ps1` 与 `Build-WeChat.ps1` 要求 PowerShell 7；`Start-Local.ps1` 建议用 PowerShell 7。

## 统一验收入口

```powershell
.\scripts\Verify-Delivery.ps1                              # 全部步骤
.\scripts\Verify-Delivery.ps1 -Scope backend                # 只跑后端回归
.\scripts\Verify-Delivery.ps1 -Scope build -WeChat          # 只跑三端构建
.\scripts\Verify-Delivery.ps1 -Scope checks                 # 只跑页面逻辑检查
.\scripts\Verify-Delivery.ps1 -Scope backend -Competition   # 正式 90 轮竞争
$appId = Read-Host '输入授权 AppID'
.\scripts\Verify-Delivery.ps1 -Scope build -WeChat -AppId $appId
```

| 参数 | 说明 |
| --- | --- |
| `-Scope all\|backend\|build\|checks` | 默认 `all`。`all` 依次执行：环境检查、后端完整回归、`admin-web` 构建、`tourist-web` 构建、微信小程序编译、五项页面逻辑检查，共 10 步 |
| `-RunRoot` | 本轮输出目录；默认 `草稿/verify/<时间戳>`。目录已存在时直接拒绝，必须使用新路径 |
| `-TestClass` | 只运行后端某个测试类（如 `M58ClosureIntegrationTest`） |
| `-Competition` | 后端竞争轮次改为正式档位：基础竞争 20 轮、闭园竞争 5 轮；默认各 1 轮 |
| `-SkipInstall` | 不自动执行 `npm ci`；缺少依赖时构建会失败 |
| `-WeChat`、`-AppId`、`-ApiOrigin` | `build` 作用域下编译小程序；`all` 已包含编译，`-AppId` 可指定授权 AppID |
| `-MySqlBin`、`-Mvn17` | 覆盖 MySQL bin 目录与 JDK 17 Maven 入口，换机时使用 |

演示模式 `Start-Local.ps1 -Profile demo` 使用 `ticket_booking_demo_initial`，仅初始化阳光学院及默认管理员、游客，不预置场次。

各步骤实际执行内容：

- **后端完整回归**：调用 `scripts/internal/test/m55/Invoke-M55Regression.ps1`。脚本要求本机 `127.0.0.1:3306` 空闲，临时初始化一个 MySQL 8.4 实例，创建隔离测试库，在 `server/` 下执行 `mvn verify`（或 `-TestClass` 定向），结束后停止该实例，临时数据与日志保留在本轮草稿中。不会接管或读写已有开发库、演示库。输出在 `<RunRoot>/backend/regression-<时间戳>/`，含 `summary.json`、`logs/full-regression.log` 与 `data/`。
- **网页构建**：`admin-web`、`tourist-web` 在缺少 `node_modules` 且未传 `-SkipInstall` 时先按锁文件执行 `npm ci --prefer-offline`，再执行 `npm run build`，产物分别在 `草稿/admin-web-build`、`草稿/tourist-web-build`。
- **微信小程序编译**：调用 `Build-WeChat.ps1`，复用 `草稿/weixing-build` 下与锁文件一致的依赖，产物在 `草稿/weixing-build/runs/<批次>/mp-weixin`，导入微信开发者工具即可预览或上传。
- **页面逻辑检查**（Node，使用真实页面源码与共享模块，仅模拟网络和平台接口，不开端口、不连数据库）：
  - `internal/test/Check-M51Pages.cjs`：下单、报价变更、丢响应恢复、分页、单票取码等逻辑；
  - `internal/test/Check-M52Pages.cjs`：搜索、日历、相册与下单限制；
  - `internal/test/Check-M53Pages.cjs`：订单、取消、退款、票面与隐藏门禁；
  - `internal/test/m56/Check-M56Nearby.mjs`：周边组件及降级；
  - `internal/test/m55/weixin/check-m55-ticket.cjs --strict`：微信电子票展示、复核与复制门禁。

每个步骤在终端输出 `[通过]` / `[失败]`；全部结束后写出 `<RunRoot>/summary.json`（`completedAt`、`scope`、`competition`、`passed`、`failed`）。全部通过退出码 0，任一失败退出码 1。草稿中的正式验收证据保留；过程文件清理按项目的归档与确认规则执行。

## 专项测试与内部布局

```text
scripts/internal/
├── Local-Environment.ps1          工具定位、凭据读取与共用函数
├── dev/Start-Local.ps1            本地启动实现
├── build/Build-WeChat.ps1         小程序编译实现
├── deploy/Test-Environment.ps1    环境检查实现
└── test/
    ├── Check-M51Pages.cjs
    ├── Check-M52Pages.cjs
    ├── Check-M53Pages.cjs
    ├── m55/                       后端回归、真实 HTTP 核销、浏览器与模拟相机专项
    └── m56/Check-M56Nearby.mjs
```

- **后端完整回归与真实 HTTP 核销**：说明见 [m55/README.md](internal/test/m55/README.md)。`Invoke-M55Regression.ps1` 只跑 `mvn verify`；`Invoke-M55Http.ps1` 用已构建的 JAR 启动独立 MySQL、后端和真实 HTTP 核销/对账脚本。例：

  ```powershell
  .\scripts\internal\test\m55\Invoke-M55Http.ps1 -JarPath .\草稿\server-build\ticket-booking-server-0.1.0-SNAPSHOT.jar
  ```

  输出默认在 `草稿/M5.5/复跑/http-<时间戳>/`，包含 `evidence.json`、日志与临时库。JAR 由 `mvn verify` 构建到 `草稿/server-build/`。

- **游客网页票面专项**（Chromium/Playwright）：见 [m55/web/README.md](internal/test/m55/web/README.md)。脚本要求先复制到 `草稿/M5.5/web/<批次>/web` 再从测试批次运行，不在源码目录生成构建。
- **核销台模拟相机专项**（Chromium/Playwright）：见 [m55/checker/README.md](internal/test/m55/checker/README.md)，包含二维码主线与生命周期用例。
- **微信票面页面逻辑独立运行**：

  ```powershell
  node .\scripts\internal\test\m55\weixin\check-m55-ticket.cjs --strict
  ```

  输出用例明细与 `SUMMARY total=... passed=... failed=...`；最后一项 `manual_pending` 属于人工确认备注，不影响退出码。

分阶段里程碑编号（M5.1、M5.5 等）是这些专项测试在项目建设期间的名称，脚本行为与当前目录中的代码一一对应。

## 结果核对

- 本轮实测以终端 `[通过]` / `[失败]` 与 `summary.json` 为准；后端回归另见 `regression-<时间戳>/summary.json` 中的 `mvnExit`、`buildSuccess` 与逐类测试统计。
- 2026-12-24 本目录的复验记录（10/10 步骤、153 项后端测试、74 项真实 HTTP 核销）与更早的联合验收结果、性能数据一起列在[交付说明](../docs/交付说明.md)第 5、6、7 节。更早的原始记录只作为这些结论的出处，运行本目录不需要访问它们。
