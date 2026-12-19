# M5.5 游客网页票面测试（正式最小源码包）

本目录是 `2be69eb` 上跑出 **26/26 生产构建全量通过** 的测试源码包。它用真实本机 Chrome（Chromium 内核）+ Playwright route mock 加载真实 `tourist-web` 页面；**接口均是 mock，不是真实后端**。只运行游客网页，不含核销台 `run-checker.cjs`。

## 文件

- `run-tourist.cjs`
- `vite.tourist.config.mjs`
- `lib/common.cjs`、`lib/server.cjs`、`lib/report.cjs`、`lib/fixtures.cjs`、`lib/tourist-mock.cjs`、`lib/tourist-session.cjs`

不依赖本目录的 `node_modules`；沿用仓库现有 `tourist-web/node_modules`、全局 Playwright 与本机 Chrome。`--help` / `--list` 可原地查看；**其他参数在本正式目录会被拒绝并退出 2**，避免在 `scripts/` 下生成构建和证据。

## 按批次复制到草稿后运行

从仓库根执行，新建一个尚未使用的批次目录（示例批次 `20261220-m55-web`）：

```powershell
$src = '.\scripts\test\m55\web'
$dst = '.\草稿\M5.5\20261220-m55-web\web'
if (Test-Path -LiteralPath $dst) { throw "批次目录已存在，换一个新批次：$dst" }
New-Item -ItemType Directory -Force -Path $dst | Out-Null
Copy-Item -Path (Join-Path $src '*') -Destination $dst -Recurse
Set-Location $dst

# 页面 26 项（生产构建态；构建、缓存、证据全部落在当前草稿副本）
node .\run-tourist.cjs --mode built --out .\evidence\formal-built-20261220
node .\run-tourist.cjs --list
```

复制后的 web 目录位于 `草稿/M5.5/<批次>/web`，脚本向上四级仍能定位仓库根和 `tourist-web`，并只会在副本内生成以下内容：

| 内容 | 位置 |
| --- | --- |
| Vite 构建产物 | `<批次>/web/.build/tourist` |
| Vite 缓存 | `<批次>/web/.cache/tourist` |
| 证据/日志/截图 | `<批次>/web/evidence/...`（或 `--out` 指定、但必须位于当前 web 内） |
| 原正式证据 | 不读写；始终留在原处 |

不要修改或覆盖 `web/evidence` 里已经采集的批次；重跑请新建独立批次或新的 `--out` 子目录。复制命令只新增批次目录，不删除任何现有文件。

## 选项与边界

```text
--mode dev|built     dev 用 Vite 开发服务；built 先构建再静态服务运行
--only WT-01,WT-24   自选用例
--out <dir>          证据目录，必须在当前 web 目录内
--port <n>           dev 默认 58401，built 默认 58411
--headed             显示浏览器窗口
```

环境变量：`WT_PLAYWRIGHT_MODULE` / `PLAYWRIGHT_MODULE`、`WT_CHROMIUM_EXECUTABLE`、`TOURIST_WEB_DIR`。不设置 `/api` 代理，所有 `/api/v1/**` 请求由 route mock 返回；没有真实数据库或后端。

2026-12-20 在 `2be69eb` 的原始证据：`草稿/M5.5/双端票面验收/web/evidence/`（生产构建全量 26/26）。本正式包复制出来不会触碰它。
