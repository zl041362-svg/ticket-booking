# 旅游景点门票预订系统

基于 Spring Boot、MySQL、Vue 3 和 uni-app 的毕业设计项目。游客网站、微信小程序与管理后台共用后端服务、账号、订单、票额和核销状态，支持游客电脑购票、手机接续取票以及景区现场管理。支付及退款采用模拟交易。

**当前交付版本** [m5-delivery](https://github.com/zl041362-svg/ticket-booking/tree/m5-delivery) · [M5 验收基线 m5-baseline](https://github.com/zl041362-svg/ticket-booking/tree/m5-baseline) · 数据库 Flyway V23

M5.P0–M5.9 已完成联合验收，后续按 [全过程实施计划 V1.5](docs/交付依据/全过程实施计划_V1.5.md) 开展 M4.3 现场观察与 M4.4 最终交付。

## 系统功能

| 使用端 | 核心功能 |
| --- | --- |
| 游客网站（电脑及手机浏览器） | 景点搜索、相册、日历、票价及余票查询、下单、模拟支付、取消、逐张电子票、退票、周边餐饮住宿、站内消息 |
| 微信小程序 | 与游客网站共享账号和交易数据，支持两端独立交易、跨端续付、取票、退票及消息同步 |
| 管理后台 | 景点及相册维护、场次、票量、票价、批量排期、订单查询、退款审核、临时闭园及恢复、操作日志、对账和历史收盘 |
| 核销员 | 按授权景点使用手输、图片或电脑摄像头核销，支持多人订单逐票核销及重复核销拦截 |

真实周边地点查询使用高德 Web 服务，演示可使用固定样例。配置详见 [周边推荐接口与复跑](docs/M5.6/接口与复跑.md)。

## 项目结构

```text
ticket-booking/
├── server/       Java 17 + Spring Boot 3.5.16、Flyway 11.20.3、MySQL 8.4
├── admin-web/    Vue 3 管理及核销后台
├── tourist-web/  Vue 3 响应式游客购票网站
├── weixing/      uni-app + Vue 3 微信小程序
├── shared/       前端共用业务契约及工具
├── scripts/      启动、构建、验证及部署入口
└── docs/         实施计划、交付说明、正式验收及原始证据
```

三个前端分别管理自己的 `package.json` 和 `package-lock.json`。本机依赖缓存、构建产物、运行日志与临时验收数据按项目规则落在忽略目录或 `草稿/`。

## 在这台电脑上启动

### 1. 准备环境

Windows PowerShell 7、JDK 17、Maven、MySQL 8.4、Node 20.19+ 或 22.12+（验收使用 Node 24）。微信真机预览另需微信开发者工具及授权 AppID。新电脑按照 [开发环境与换机配置](docs/部署说明/开发环境.md) 准备数据库、账户及工具环境变量。

```powershell
.\scripts\deploy\Test-Environment.ps1
```

### 2. 启动后端

确认 MySQL 已启动，数据库及最小权限账户已准备好。默认后端监听 `127.0.0.1:8080`，开发库为 `ticket_booking_dev`。数据库凭据由环境变量或本机凭据文件提供。Flyway 首次启动自动迁移至 V23，开发配置单独加载示例数据。

```powershell
.\scripts\Start-Local.ps1
```

### 检查基础链路

另开 PowerShell 窗口检查健康状态和独立演示场次。健康状态应为 `UP`，默认样例场次应返回票额及北京时间。

```powershell
Invoke-RestMethod 'http://127.0.0.1:8080/actuator/health'
Invoke-RestMethod 'http://127.0.0.1:8080/api/v1/sessions/DEMO-AM-001'
```

### 3. 启动两个网页

分别在两个 PowerShell 窗口从仓库根目录运行；首次准备依赖时执行 `ci`，已有匹配锁文件的依赖可以复用。

```powershell
# 管理后台
npm.cmd --prefix admin-web ci --prefer-offline
npm.cmd --prefix admin-web run dev
```

```powershell
# 游客网站
npm.cmd --prefix tourist-web ci --prefer-offline
npm.cmd --prefix tourist-web run dev
```

| 客户端 | 本机地址 | 说明 |
| --- | --- | --- |
| 管理后台 | http://127.0.0.1:5173/ | [管理员与核销员使用说明](admin-web/README.md) |
| 游客网站 | http://127.0.0.1:5174/ | [游客网站使用与构建说明](tourist-web/README.md) |

前端默认代理到后端 `http://127.0.0.1:8080`，自定义端口时先设置 `TICKET_API_ORIGIN`。两个生产网页的构建命令分别为 `npm.cmd --prefix admin-web run build` 和 `npm.cmd --prefix tourist-web run build`。

### 4. 编译微信小程序

```powershell
.\scripts\Build-WeChat.ps1 -ApiOrigin 'http://127.0.0.1:8080'
```

用微信开发者工具导入打印的编译产物目录。授权 AppID、手机预览及局域网配置见 [微信小程序说明](weixing/README.md)。

## 双端局域网联调

使用独立演示库，电脑和手机连接同一网络。将下方 IP 替换为电脑当前可达的私网地址，再让两个网页与小程序使用同一个后端。

```powershell
.\scripts\Start-Local.ps1 -Profile demo -LanAddress 192.168.1.20
```

网页开发服务默认监听回环地址；手机浏览器需要可达的演示站点，普通微信预览需要按微信端文档配置授权 AppID 与域名。正式部署入口见 [M5 交付说明](docs/M5.9/阶段交付.md)。近期可购场次使用 [M5 动态演示样本](docs/M5.1/制样与复跑.md)，避免历史场次日期影响体验。

## 联合验收结果

| 项目 | 结果 |
| --- | --- |
| 完整后端回归 | 139/139 |
| 并行场次查询专项 | 120/120 |
| 正式竞争 | 90/90 |
| 正式性能 | 45/45 轮，462,554 条正式请求全部成功，15 项 P95 达标 |
| 迁移与恢复 | V23 空库、V16 历史升级、数据库与图片联合恢复通过 |
| 三端及设备 | 桌面网页、Android 手机浏览器、微信真机、实体摄像头核销通过 |

性能问题修复后按影响范围完成复验，原真机证据已归档。全部统计口径和原始证据见 [M5.9 联合验收](docs/M5.9/验收记录.md) 与 [性能验收](docs/M5.9/性能验收.md)。

## 文档与复验

| 入口 | 内容 |
| --- | --- |
| [阶段交付说明](docs/M5.9/阶段交付.md) | 交付范围、版本、部署、验收和后续安排 |
| [完整文档索引](docs/README.md) | M0–M5 各阶段交付记录及原始需求 |
| [需求验收索引](docs/需求验收索引.md) | R01–R19 验收依据 |
| [复建与复跑](docs/M5.9/复建与复跑.md) · [脚本索引](scripts/README.md) | 构建、隔离库、竞争、性能及设备复验 |
| [全过程实施计划 V1.5](docs/交付依据/全过程实施计划_V1.5.md) | 进度、现场观察及最终交付任务 |
| [历史演示与回归](docs/部署说明/历史演示与回归.md) | 早期演示和票务样例及历史基线的复验步骤 |
