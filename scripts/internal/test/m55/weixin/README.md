# 微信电子票逻辑测试

加载项目实际的 `weixing/src` 页面脚本和 `shared/` 共用契约，模拟时钟、定时器、uni API、网络请求和 canvas，检查逐票状态切换、账号隔离、二维码有效性及网络恢复行为。

## 运行

在项目根目录使用 Node.js 执行：

```powershell
node .\scripts\internal\test\m55\weixin\check-m55-ticket.cjs --list
node .\scripts\internal\test\m55\weixin\check-m55-ticket.cjs --strict
```

定向测试可传 `--case XT-01`；`--strict` 将跳过项目计为失败。程序默认从脚本目录向上五级定位项目根，也可通过 `TICKET_M55_REPO` 指定。

## 证据输出

默认只输出控制台。若要留存新结果，使用项目 `草稿/` 下的新文件路径：

```powershell
$report = '草稿/M5.5/weixin-' + (Get-Date -Format 'yyyyMMdd-HHmmssfff') + '.json'
node .\scripts\internal\test\m55\weixin\check-m55-ticket.cjs --strict --out $report
```

脚本拒绝覆盖已有证据文件。退出码 `0` 表示本轮通过，`1` 表示存在失败或严格模式跳过，`2` 表示参数、路径或环境错误。

35 项自动用例在项目验收中全部通过。人工设备项目使用真实手机或服务完成，实际设备与跨端结果见 [交付说明](../../../../../docs/交付说明.md)。
