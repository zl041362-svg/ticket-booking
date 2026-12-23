# 后端回归与真实 HTTP 验收

本目录提供隔离数据库回归及真实 HTTP 核销对账。后端业务测试位于 `server/src/test/`，工具自动启动临时 MySQL 实例，检测端口归属并在结束时关闭本次启动的服务。

## 全量与定向回归

从项目根目录使用 PowerShell 7 执行：

```powershell
.\scripts\Verify-Delivery.ps1 -Scope backend
.\scripts\Verify-Delivery.ps1 -Scope backend -Competition
.\scripts\Verify-Delivery.ps1 -Scope backend -TestClass M55RedemptionPreviewIntegrationTest
```

默认执行 Maven `verify`、基础交易竞争各一轮及闭园竞争各一轮。`-Competition` 启用三类基础竞争各 20 轮和六类闭园竞争各 5 轮。当前版本统一验收记录为 153 项、24 个测试类、零失败和零跳过。

回归使用端口 3306，并要求该端口空闲。脚本建立 `ticket_booking_test`、`ticket_booking_m31` 与随机名称竞争专库，生成随机账户后运行测试，结果、原始日志和临时数据库位于 `草稿/verify/`（统一入口）或 `草稿/M5.5/复跑/`（直接调用内部入口）。

## 真实 HTTP 核销

先完成后端构建，然后执行：

```powershell
.\scripts\internal\test\m55\Invoke-M55Http.ps1 `
    -JarPath .\草稿\server-build\ticket-booking-server-0.1.0-SNAPSHOT.jar
```

默认从 MySQL 33611–33630 和 HTTP 18111–18130 选择空闲回环端口，可用 `-MySqlPort` 和 `-HttpPort` 指定。这项验收启动真实后端与隔离数据库，执行电子票、预检、确认核销、失败恢复及票额对账等 74 项检查，最后关闭服务。`evidence.json` 保存脱敏结果。当前实测 74/74 通过。

## 工具与参数

| 参数 | 用途 |
| --- | --- |
| `-RepoRoot` | 项目根路径，默认由脚本位置推导 |
| `-RunRoot` | 本轮输出根目录 |
| `-MySqlBin` | 覆盖 MySQL 的 bin 目录，默认根据已配置的 mysql 客户端定位 |
| `-Mvn17` | 覆盖 Maven 命令，默认使用项目环境解析 |
| `-JavaHome` | HTTP 入口可覆盖 JDK 17 目录 |
| `-TestClass` | 定向运行回归测试类 |
| `-VerifyScript` | HTTP 入口可覆盖 Node 验证脚本 |

通用工具配置、数据库演示及实测结果见 [交付说明](../../../../docs/交付说明.md)。
