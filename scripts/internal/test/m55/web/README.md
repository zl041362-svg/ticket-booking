# 游客网页票面测试

通过真实 Chrome 浏览器与 Playwright 加载项目的游客网页，使用受控的 route mock 确认票面、账号切换、二维码、失效、弱网和请求恢复。该专项使用模拟接口与测试数据；真实后端业务由 [HTTP 核销及回归测试](../README.md) 验收。

## 运行准备

准备与 `tourist-web/package-lock.json` 匹配的依赖、Playwright 与 Chrome。脚本支持 `WT_PLAYWRIGHT_MODULE`、`WT_CHROMIUM_EXECUTABLE` 指定已安装工具。为了将浏览器日志、构建缓存和验证结果放在过程目录，请从项目根目录运行：

```powershell
$src = '.\scripts\internal\test\m55\web'
$dst = '.\草稿\M5.5\web\run-' + (Get-Date -Format 'yyyyMMdd-HHmmssfff') + '\web'
if (Test-Path -LiteralPath $dst) { throw '验收目录已存在' }
New-Item -ItemType Directory -Path $dst -Force | Out-Null
Copy-Item -Path (Join-Path $src '*') -Destination $dst -Recurse
Push-Location $dst
try {
    node .\run-tourist.cjs --mode built
} finally {
    Pop-Location
}
```

脚本从测试目录向上自动查找包含 `server/pom.xml` 和 `tourist-web/package.json` 的项目根目录，也可通过 `TICKET_REPO` 显式指定。生产构建、缓存与本轮截图分别保存在草稿批次内的 `.build/`、`.cache/` 和 `evidence/`。 如果项目目录尚未初始化 Git，版本信息采集可能打印 Git 提示，测试结果仍以用例统计与退出码为准。

## 可选参数

| 参数 | 用途 |
| --- | --- |
| `--list` | 列出用例 |
| `--mode dev` / `--mode built` | 开发态或生产构建态 |
| `--only WT-01,WT-24` | 运行指定用例 |
| `--out <目录>` | 本轮输出目录，需要位于当前草稿 web 目录内 |
| `--port <端口>` | 端口；开发态默认 58401、生产构建态默认 58411 |
| `--headed` | 显示浏览器 |

项目的联合验收已完成游客网页票面 26 项检查。完整的验收范围见 [交付说明](../../../../../docs/交付说明.md)。
