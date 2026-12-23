# 旅游景点门票预订系统

旅游景点门票预订系统面向游客、景区管理员和核销员，提供景点查票、门票预订、模拟支付、电子票、退票、现场核销和配套景区服务。游客网站与微信小程序共享账号、订单及票务状态，管理后台负责景区运营与入园管理。

## 功能

| 使用端 | 功能 |
| --- | --- |
| 游客网站 | 景点搜索与相册、游玩日历、票价余票、购票、支付、取消、电子票、退票、餐饮住宿推荐及消息通知 |
| 微信小程序 | 同账号跨端续付、取票和退票，支持与网站相同的游客业务 |
| 管理后台 | 景点与票种、场次票额、建场时配置初始票种及价格、批量排期、订单查询、退票审核、临时闭园和恢复、核销员、操作日志及报表核对 |
| 核销台 | 手输票码、二维码图片、电脑摄像头识码、逐票核销与重复核销拦截 |

支付与退款均为模拟交易，无真实扣款。

## 项目结构

```text
ticket-booking/
├── README.md        本文件
├── server/          Spring Boot 后端、Flyway 数据库迁移及测试
├── admin-web/       Vue 3 管理与核销后台
├── tourist-web/     Vue 3 游客购票网站
├── weixing/         uni-app 微信小程序
├── shared/          共用业务契约与工具
├── scripts/         环境检查、启动、构建及统一验收入口
│   ├── README.md    验收脚本说明
│   └── internal/    支撑实现与专项测试
├── docs/
│   └── 交付说明.md  功能、部署、配置、验收结果与实施历程
├── .gitignore
└── .gitattributes
```

构建产物、运行日志和临时数据统一放在 Git 忽略的 `草稿/`，目录由脚本按需创建。正式验收证据按项目归档和清理规则保留。

## 环境与启动

- Windows PowerShell 7、JDK 17、Maven 3.9、MySQL 8.4。
- Node.js 20.19+ 或 22.12+（验收环境为 Node 24）。
- 微信端另需微信开发者工具，真机预览使用已授权的 AppID。

首次运行，按[交付说明中的数据库与配置](docs/交付说明.md#4-数据库与配置)准备数据库、账号及管理员。所有命令均从项目根目录执行，后端与两个网页分别在独立终端启动。先检查环境，首次安装前端锁定依赖：

```powershell
.\scripts\Test-Environment.ps1
npm.cmd --prefix admin-web ci --prefer-offline
npm.cmd --prefix tourist-web ci --prefer-offline
```

启动三个服务：

```powershell
.\scripts\Start-Local.ps1 -Profile demo
npm.cmd --prefix admin-web run dev
npm.cmd --prefix tourist-web run dev
```

| 服务 | 地址 |
| --- | --- |
| 后端健康检查 | http://127.0.0.1:8080/actuator/health |
| 管理后台 | http://127.0.0.1:5173/ |
| 游客网站 | http://127.0.0.1:5174/ |

微信小程序编译后导入微信开发者工具：

```powershell
.\scripts\Build-WeChat.ps1 -ApiOrigin 'http://127.0.0.1:8080'
```

手机局域网联调、真实高德地点服务、管理员与演示数据配置见[交付说明](docs/交付说明.md)及[微信小程序使用说明](weixing/README.md)。

各客户端单独说明：

- [管理及核销后台](admin-web/README.md)
- [游客购票网站](tourist-web/README.md)
- [微信小程序](weixing/README.md)

## 初始演示账号

初始演示库 `ticket_booking_demo_initial` 仅包含景点 **阳光学院**（编码 `SUNSHINE`，含简介、开放时间、公告、退票说明、相册及高德参考点）及以下两个账号；没有预置场次、票种、订单或核销记录，可由管理员按需要创建。原 `ticket_booking_demo` 保留历史演示数据。

启动 `-Profile demo` 时，项目会在演示库中自动初始化下列账号。已存在的账号不会被覆盖。

| 角色 | 用户名 | 密码 | 登录入口 |
| --- | --- | --- | --- |
| 管理员 | `admin` | `123456` | [管理后台](http://127.0.0.1:5173/) |
| 游客 | `tourist` | `123456` | [游客购票网站](http://127.0.0.1:5174/) / 微信小程序 |

账号仅用于本地演示。普通游客注册及核销员创建仍要求至少 8 位密码。

## 验收

```powershell
.\scripts\Verify-Delivery.ps1
```

统一验收包含环境检查、隔离数据库后端回归、三端生产构建和页面逻辑检查。正式竞争测试可使用 `-Scope backend -Competition`。当前应用使用 Flyway V23，最近一轮统一验收 10/10 步骤通过，153 项后端测试零失败、零跳过，74 项真实 HTTP 核销及对账通过。

脚本参数、每一步的执行内容、输出位置与结果判读见[验收脚本说明](scripts/README.md)。

## 文档

- [交付说明](docs/交付说明.md)：功能范围、部署配置、验收结果、性能数据与实施历程
- [验收脚本说明](scripts/README.md)：入口、参数、内部组织与产物位置
- [后端与专项验收入口](scripts/internal/test/m55/README.md)：后端回归与真实 HTTP 核销的专项运行说明
- 历史联合验收的原始记录与证据见[交付说明第 10 节](docs/交付说明.md#10-运维备份与验收出处)所列出处
