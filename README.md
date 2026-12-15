# 旅游景点门票预订系统

Java 17 和 MySQL 8.4 为微信小程序和网页后台提供统一的票务接口。M0 至 M4.2 已验收，固定版本见 [M4.1 基线](https://github.com/zl041362-svg/ticket-booking/tree/m4.1-baseline) 和 [M4.2 基线](https://github.com/zl041362-svg/ticket-booking/tree/m4.2-baseline)。

目前先完成 M5 开工整理和功能扩展，之后接回 M4.3 现场验收。[阶段收尾与现场交接](<docs/M4/阶段收尾与现场交接.md>) 汇总已验收材料、三套现场样本和观察记录要求。环境和空库复建见 [M4.1 复建说明](<docs/M4.1/复建与交接.md>)，项目范围见 [实施计划](<docs/交付依据/毕业设计实施计划.md>) 与 [PRD](<docs/交付依据/旅游景点门票预订系统_PRD.md>)。

## M5 开工结构

- 管理后台的页面、接口、组件、会话、工具与样式均归入 `admin-web/src` 的相应目录。
- 小程序继续由 `weixing/src/pages.json` 注册页面，购票、契约、支付和会话模块集中在 `weixing/src/services`。
- [游客网站基础工程](<tourist-web/README.md>) 使用独立的 Vue 和 Vite 入口，M5.3 在此接入购票与订单业务。
- [脚本索引](<scripts/README.md>) 汇总开发、构建、验证和部署入口。[开发环境与换机配置](<docs/部署说明/开发环境.md>) 记录可配置项。归档验收证据按原路径复验。

- [M5.P0 验收记录](<docs/M5.P0/验收记录.md>) 记录整理范围及回归结果。

## 项目导航

| 要找什么 | 位置 |
| --- | --- |
| 本地启动、构建与验收夹具 | [正式脚本](scripts/) · [本地启动步骤](#在这台电脑上启动) |
| 后端、数据库迁移和正式集成测试 | [后端源码](server/src/main/) · [Flyway 迁移](server/src/main/resources/db/migration/) · [集成测试](server/src/test/) |
| 网页后台、微信端和共用契约 | [网页源码](admin-web/src/) · [微信端说明](weixing/README.md) · [共享模块](shared/) |
| 当前阶段、需求与验收证据 | [M4.3 现场准备](<docs/M4/阶段收尾与现场交接.md>) · [需求验收索引](<docs/需求验收索引.md>) |
| 正式报告、截图和历史计划 | [交付目录](docs/) · [历史计划](<docs/历史计划/>) |

## 阶段记录

| 阶段 | 验收入口 |
| --- | --- |
| M0 双端联调 | [验收报告](<docs/M0-小程序/验收报告.md>) |
| M1.1 下单占票与电脑查单 | [开发报告](<docs/M1.1开发报告_12.04.docx>) · [接口](<docs/M1.1/接口契约.md>) |
| M1.2 模拟支付与逐票出票 | [开发报告](<docs/M1.2开发报告_12.05.docx>) · [接口](<docs/M1.2/接口契约.md>) |
| M1.3 主动取消、超时关单与恢复 | [验收报告](<docs/M1.3/验收报告_12.05.md>) |
| M2.1 后台配置与景点授权 | [验收报告](<docs/M2.1/验收报告_12.06.md>) · [接口](<docs/M2.1/接口契约.md>) |
| M2.2 整单退票、审核及失败恢复 | [验收报告](<docs/M2.2/验收报告_12.06.md>) · [接口](<docs/M2.2/接口契约.md>) |
| M2.3 逐票核销与二维码图片入口 | [验收记录及手机复现步骤](<docs/M2.3/验收记录_12.07.md>) |
| M3.1 流水与跨日夹具 | [逐笔对账和重建方式](<docs/M3.1/跨日验收_12.07.md>) |
| M3.2 报表与历史收盘 | [真实浏览器和 MySQL 验收](<docs/M3.2/验收记录_12.07.md>) · [需求验收索引](<docs/需求验收索引.md>) |
| M4.1 固定版本与正式竞争 | [验收记录](<docs/M4.1/验收记录.md>) · [复建与交接](<docs/M4.1/复建与交接.md>) |
| M4.2 性能实测 | [正式结果与论文表格](<docs/M4.2/验收记录.md>) · [复跑与指标口径](<docs/M4.2/复跑与口径.md>) |

## 过程文件

临时复验文件按里程碑放在 `草稿/<阶段>/`。运行日志放在 `草稿/运行日志/` 或当次里程碑的草稿批次。开发和构建仍使用现有的 `草稿/server-build`、`草稿/admin-web-build` 和 `草稿/weixing-build`。其中 `草稿/weixing-build/node_modules` 提供当前微信编译器。正式测试、验收截图和交付报告保存在 `server/src/test` 或 `docs`。

## 在这台电脑上启动

复用全局 `mvn17.cmd`、`C:/AboutPATH/maven-repo` 和已配置的 MySQL 8.4 实例。数据库监听 `127.0.0.1:3306`。开发、测试、演示账号从本机 `%LOCALAPPDATA%/TicketBooking/mysql84` 读取对应的凭据文件。

后端固定 Spring Boot 3.5.16 与 Flyway 11.20.3。Flyway 版本单独固定，用于匹配本机 MySQL 8.4。

从本项目根目录执行：

```powershell
.\scripts\Start-Local.ps1
```

如果机器已停止 MySQL，先用本机已配置的 MySQL 实例启动器启动 8.4，再运行后端。后端默认使用 `ticket_booking_dev`，在首次连接该库时运行 Flyway 库表迁移和本地种子。用 `-Profile test -Port 18080` 可在测试库运行第二份后端。

## 检查基础链路

```powershell
Invoke-RestMethod 'http://127.0.0.1:8080/actuator/health'
Invoke-RestMethod 'http://127.0.0.1:8080/api/v1/sessions/DEMO-AM-001' | ConvertTo-Json
```

第一条应返回 `UP`。第二条从数据库读取青岚山景区的示例场次，三个时刻带北京时间偏移 `+08:00`，初始票额为上限 6、可用 6、预留 0、已售 0。编号合法但无对应场次时返回 404，编号格式无效时返回 400。

正式结构迁移在 `server/src/main/resources/db/migration`，示例数据通过 `local` 配置单独加载。构建产物、本地校验脚本和临时运行日志放在 `草稿`。后端默认仅监听本机回环地址。

## 双端局域网联调

电脑和手机连接同一网络后，通过 `ipconfig` 查看电脑正在使用的网卡 IPv4 地址。从项目根目录启动演示库服务，将示例 IP 换成当前地址。

```powershell
.\scripts\Start-Local.ps1 -Profile demo -LanAddress 192.168.1.20
```

脚本启动时打印场次查询地址。缺省启动继续使用本机地址，局域网参数只允许演示库，并绑定指定网卡地址。切换网络后重新确认 IP。

从项目根目录启动网页后台和微信版时，两端都读取 `TICKET_API_ORIGIN`。在各自的 PowerShell 窗口将它设为同一个演示后端地址。后端按默认方式运行在 `127.0.0.1:8080` 时，可以省略该变量。

```powershell
cd .\admin-web
npm.cmd ci
$env:TICKET_API_ORIGIN = 'http://192.168.1.20:8080'
npm.cmd run dev
```

电脑浏览器打开 `http://127.0.0.1:5173/`，输入 `DEMO-AM-001`。网页使用 Vite 的同源代理转发 `/api`。小程序按 [微信端启动说明](weixing/README.md) 编译并导入开发者工具，再用手机微信打开预览。验收时修改演示景区名称，双端刷新应显示同一场次编号和更新后的名称。

场次接口发送 `Cache-Control: no-store`。页面刷新时重新请求后端，以读取当前票额和场次资料。网页和微信端共用 `shared/session-contract.mjs` 校验场次时间及四项票额，连接失败时页面会显示请求地址。

### M1.1 演示下单与查单

演示库启动时可以指定本机的管理员凭据文件。示例使用 `TicketBooking/admin-demo.xml`。首次使用前通过 Windows 凭据对话框保存管理员账号，凭据文件放在本机用户数据目录。已创建的演示管理员应继续使用原凭据。

```powershell
$adminFile = Join-Path $env:LOCALAPPDATA 'TicketBooking/admin-demo.xml'
if (!(Test-Path -LiteralPath $adminFile)) {
    [void][IO.Directory]::CreateDirectory((Split-Path -Parent $adminFile))
    Get-Credential -Message '为演示库设置本机管理员账号' | Export-Clixml -LiteralPath $adminFile
}
.\scripts\Start-Local.ps1 -Profile demo -LanAddress 192.168.1.20 -AdminCredentialFile $adminFile
```

微信端在场次页注册或登录虚构游客，选 `DEMO-AM-001` 的普通票，买 2 张。电脑浏览器打开后台「订单查询」，管理员登录后输入微信端显示的订单号。全新演示数据的预期是待支付、应付 160 元，场次可用 4 张、预留 2 张、已售 0 张。异常提交先按请求标识查询结果，再以原标识重试。模拟支付转为已售；主动取消或超时关单实际提交后才释放预留。重复试用时优先使用独立测试场次。

[M1.1 接口契约](<docs/M1.1/接口契约.md>)

#### 复建付款前样例

在一个 PowerShell 窗口用 `.\scripts\Start-Local.ps1 -Profile test -Port 18081` 启动测试后端。在另一个窗口执行：

```powershell
$tourist = Get-Credential -Message '输入测试游客的账号和密码'
$fixture = .\scripts\New-PendingOrderFixture.ps1 -TouristCredential $tourist
$fixture | ConvertTo-Json -Depth 6
```

每次在测试库生成一个新场次和一笔待支付订单。同一个测试游客可以反复生成样例。返回订单号、请求标识、支付截止、占票前后的余额及唯一预留事件。可继续用该测试游客登录并读取本单。示例两张普通票共 160 元，待支付状态下可用 4 张、预留 2 张、已售 0 张。开始支付验收时生成新的有效样例。

### M1.2 模拟支付与逐票出票

微信端按景点名称或地区搜索，进入详情后查看公告、退票条件和场次。下单后从订单详情进入模拟支付。支付成功可逐张打开电子票，查看景点、入园时段、二维码和手输票码。电脑后台按同一订单号查询支付单号与出票数。

在使用 `test` 配置启动的 18081 端口复建已支付样例：

```powershell
$tourist = Get-Credential -Message '输入测试游客的账号和密码'
$paid = .\scripts\New-PaidOrderFixture.ps1 -TouristCredential $tourist
$paid | ConvertTo-Json -Depth 8
```

命令在独立场次购买两张普通票，发起模拟支付并重放原请求。它核对订单和出票查询、支付前后票额、唯一支付与两条出票事件。用于关单的待支付样例继续用上一节的命令创建。[M1.2 接口契约](<docs/M1.2/接口契约.md>)

### M1.3 取消与超时关单

游客在待支付订单页点「取消订单」，会先二次确认。后端在同一事务中将订单标为 `CLOSED`、写关闭原因与实际时间、释放预留票额并追加 `ORDER_CLOSED` 流水。支付到期当刻即被拒绝，定时扫描及服务启动补扫随后关闭仍待支付的订单。网络响应不明时小程序先查原订单，确认仍待支付后才复用原取消请求标识重试。电脑后台展示关闭结果和当前场次票额。

[M1.3 交接说明](<docs/M1.3/交接说明_12.05.md>)和[验收报告](<docs/M1.3/验收报告_12.05.md>)记录了接口、自动化检查、手机与网页同单复验结果。

### M0 验证记录

2026 年 12 月 3 日，电脑浏览器和微信开发者工具模拟器读取同一演示库场次 `DEMO-AM-001`。临时修改景区名后，两个客户端各自在原页面刷新，均显示新名称。恢复原名后，双端再次读取到原名。网页验证了刷新失败时标注上次结果，小程序验证了重复刷新合并与连接失败后的重试。

2026 年 12 月 3 日完成 M0 真机验收。手机微信通过预览进入小程序，和电脑网页分别读到 `DEMO-AM-001`。临时改名后，手机手动刷新并由测试者确认显示「双端验收景区 192547」，实际电脑浏览器显示了同一名称。验收结束后恢复了演示库原名。复现可按[微信端预览步骤](weixing/README.md)生成预览，再执行[M0 验收记录](docs/M0-小程序/验收报告.md)中的改名检查。

## 票额历史

`visit_sessions` 保存当前票额。`session_quota_events` 为每次票额变动追加一行，记录变动后的总票额、预留和已售。可用量等于总票额减去预留和已售。V2 迁移以迁移时的余额为已有场次建立期初记录。新场次建场时写入第一笔记录。早于首笔记录的查询返回空结果。

- 建场和调额使用 `SessionQuotaCommands`。调额先锁定场次，检查新总票额是否足以覆盖预留和已售，再在同一事务写入当前票额和历史记录。同一场次重复收到相同请求标识及内容时，返回原次结果。请求标识相同而内容不同时，拒绝操作。
- `SessionQuotaHistory.findBefore` 取截止时刻之前最近的一笔记录。计算北京时间某日收盘时，调用方传入北京时间次日 00:00 对应的 `Instant`。同一微秒内以记录编号排序。恰好发生在次日 00:00 的变动归入次日。
- 如果系统时钟回拨导致新调额时间早于该场次最近的一条历史，事务会回滚。系统时间恢复到最近一条记录的时刻或之后，便可沿用原请求标识重试。已成功的请求仍可直接取回原结果。
- 后续下单、关单、支付和退款使用同一事务更新订单状态、当前票额与对应历史。直接执行 SQL 修改当前票额会绕过应用记账，维护或导入时需要同时处理历史记录。管理员通过网页「场次与票额」调额，接口校验管理员角色并记录操作日志。

## 维护与回归验证

- 按业务模块组织代码。场次查询中，控制器处理 HTTP 入参和状态码，数据读取类管理 SQL 与时间映射，`VisitSession` 用不可变的 Java record 表达查询结果。新增规则时先确定由哪一层负责。跨操作的业务规则增长后，再将它们集中到独立的业务服务。
- 票额守恒和时间窗口由数据库约束兜底。下单、支付、关单等写操作实现时，在同一次事务中更新业务状态、票额与流水。应用过的迁移保留原内容，库表变化使用新的 Flyway 版本。
- 在 PowerShell 7 中运行 `./scripts/Verify-Foundation.ps1`。该命令使用独立的 `ticket_booking_test` 与默认端口 `18080`，核验本轮票额集成测试已实际执行，包括跨事务重试。随后检查场次响应及缓存规则、时区、错误格式、改库读回、库表约束和重启行为，并对照示例场次当前票额与最近一笔历史记录。运行日志按日期写入 `草稿/运行日志`。普通 `package` 跳过需要测试库凭据的集成测试。

需要打包时，在项目根目录运行：

```powershell
mvn17.cmd -B -ntp '-Dmaven.repo.local=C:/AboutPATH/maven-repo' -f 'server/pom.xml' package
```
