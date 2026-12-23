# 开发、构建、验证与部署脚本

在仓库根目录执行，已公布的根级 PowerShell 入口可继续使用。当前交付 `m5-delivery`，数据库 V23。

| 目录 | 当前入口 |
| --- | --- |
| `dev/` | `Start-Local.ps1` 启动后端，`New-WeChatPreview.ps1` 生成真机预览 |
| `build/` | `Build-WeChat.ps1` 编译小程序，产物写入 `草稿/weixing-build/runs` |
| `test/` | 基础验证、M0 联调和订单样本脚本。[M5.1 复跑](<../docs/M5.1/制样与复跑.md>) 使用 Verify-M51.ps1、Check-M51Pages.cjs、Initialize-M5Demo.sql 和 New-M5DemoData.ps1。[M5.2](<../docs/M5.2/接口与复跑.md>) 增加 Check-M52Pages.cjs，Verify-M51.ps1 加 -CalendarExample 时自动调用 Check-M52Calendar.ps1 |
| M5.3 页面回归 | [Check-M53Pages.cjs](test/Check-M53Pages.cjs) · [验收记录与复跑条件](<../docs/M5.3/验收记录.md>) |
| M5.4 批量排期回归 | [后端隔离库测试及证据](<../docs/M5.4/验收记录.md#正式后端回归>) · [后台操作与恢复](<../docs/M5.4/排期与恢复.md>) |
| M5.5 核销与票面回归 | [后端与 HTTP](test/m55/README.md) · [核销台模拟相机](test/m55/checker/README.md) · [游客网页](test/m55/web/README.md) · [微信页面](test/m55/weixin/README.md) · [验收记录](<../docs/M5.5/验收记录.md>) |
| M5.6 周边推荐 | [模拟地点及真实票务 HTTP](test/m56/Verify-M56Http.mjs) · [微信组件逻辑](test/m56/Check-M56Nearby.mjs) · [真实高德与微信真机](test/m56/Verify-M56Live.mjs) · [运行配置与复跑](<../docs/M5.6/接口与复跑.md>) |
| M5.7 站内消息 | [升级、停扫与重启、跨端 HTTP](test/m57/Verify-M57Live.mjs) · [接口与复跑](<../docs/M5.7/接口与复跑.md>) · [验收记录](<../docs/M5.7/验收记录.md>) |
| M5.8 临时闭园与跟进 | [真实发布、重启及恢复联调](test/m58/Verify-M58Live.mjs) · [接口与复跑](<../docs/M5.8/接口与复跑.md>) · [验收记录](<../docs/M5.8/验收记录.md>) |
| M5.9 联合验收 | [竞争证据归集、升级恢复、跨端和设备脚本](test/m59/) · [复建与复跑](<../docs/M5.9/复建与复跑.md>) · [性能协议与原始采样](<../docs/M5.9/性能验收.md>) |
| `deploy/` | `Test-Environment.ps1` 检查本机依赖和可选的微信 CLI |
| 现有验收入口 | 根级 M3、M4 验收脚本、`Check-M41DeliveryPages.cjs` 及 `m42/` 按归档路径及原固定标签复验；M4.2 性能脚本在 `m4.2-baseline` 检出执行，原 M4.1 锁文件比对依旧有效 |

[本机与换机配置](<../docs/部署说明/开发环境.md>) · [需求验收索引](<../docs/需求验收索引.md>)
