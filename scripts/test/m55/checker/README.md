# M5.5 核销台验收 · 最小复跑源码包

放置位置：`scripts/m55/checker`（仓库 `scripts/test/m55/checker/`）。只包含复跑所需的**源码**：fixture 生成与模拟相机、mock/请求账本、二维码主线与生命周期网络两份最终脚本，以及新批次构建入口。

**不包含**：`node_modules`、浏览器 profile、生成的 Y4M/PNG 媒体、构建产物、旧运行结果、截图和证据。正式验收证据仍在 `草稿/M5.5/核销台验收/run-2be69eb/`，本包不修改也不删除旧目录。

本包已由 Codex 纳入 `scripts/test/m55/`；最终脚本与 2be69eb 正式验收时逐字节一致（哈希见第 7 节）。本包只用于复跑测试，不是业务源码，不代表真实 T10 已验收。

## 1. 目录与依赖

```text
scripts/test/m55/checker/
  README.md
  build-run.mjs                 # 新批次构建入口（新增；只写新批次）
  fixture/
    camera-fixture.mjs          # Chromium 假设备/shim 模拟相机、轨道与 getUserMedia 记账
    request-ledger.mjs          # 预检/确认/回查请求账本、确认响应丢失注入
    build-media.mjs             # 生成 Y4M 与 PNG 媒体
    compose_media.py            # Pillow/numpy 合成画面、Y4M
    selftest.mjs / probe.html   # 夹具自检（可选）
  harness/
    mock-server.mjs             # 本地 mock API + 静态站点
  qr-mainline/
    run-qr-mainline.mjs         # 11 个二维码主线用例（A–J）
    prepare-media.mjs           # 生成票 D 虚构二维码图
  lifecycle-network/
    run-acceptance.mjs          # 15 个生命周期与网络用例（A–O）
    make-d-media.mjs            # 生成票 D 虚构二维码图
```

依赖全部复用当前环境，不安装新包：

- Node 24、`npm.cmd`、`git`、Windows `tar.exe`。
- 当前仓库 `admin-web/node_modules`（Vue/Vite/zxing-wasm）；构建时在新批次的 `source/admin-web/` 内建立指向它的 junction，不复制依赖。
- 全局 Playwright core：`C:/AboutPATH/node_global/node_modules/@playwright/cli/node_modules/playwright-core`。
- 本机 Chromium：`%LOCALAPPDATA%/ms-playwright/chromium-*/chrome-win64/chrome.exe`。
- Python（PATH 上的 `python`），带 Pillow、numpy；仅用于媒体合成。
- 可选覆盖：`TICKET_REPO`（仓库根）、`M55_PLAYWRIGHT_CORE`（playwright-core 目录）、`M55_CHROME`（chrome.exe）、`M55_PYTHON`（Python 路径）。

## 2. 新建隔离批次并复制脚本

下面的目录名只是示例。**每个新批次都换一个新的 `$New` 或 `$Batch`，不要指向 `run-2be69eb` 或任何已有证据目录。**

```powershell
$Repo = 'C:\Users\lz\Desktop\demo\ticket-booking'
$Pkg  = Join-Path $Repo 'scripts\test\m55\checker'
$New  = Join-Path $Repo '草稿\M5.5\checker-replay-20261220-01'
$Batch = Join-Path $New 'batch-01'

if (Test-Path -LiteralPath $New) { throw "请换一个全新的新验收目录：$New" }
New-Item -ItemType Directory -Force -Path $New, $Batch, "$Batch\harness", "$Batch\qr-mainline", "$Batch\lifecycle-network" | Out-Null

# 最终脚本期望：fixture 在新验收目录根，harness 和两个支线在批次目录内。
Copy-Item -LiteralPath "$Pkg\fixture" -Destination $New -Recurse
Copy-Item -Path "$Pkg\harness\*" -Destination "$Batch\harness" -Recurse
Copy-Item -Path "$Pkg\qr-mainline\*" -Destination "$Batch\qr-mainline" -Recurse
Copy-Item -Path "$Pkg\lifecycle-network\*" -Destination "$Batch\lifecycle-network" -Recurse
```

复制后应存在：

```text
$New\fixture\...
$Batch\harness\mock-server.mjs
$Batch\qr-mainline\run-qr-mainline.mjs
$Batch\lifecycle-network\run-acceptance.mjs
```

不要复制旧批次的 `.profiles`、媒体、截图或 evidence；新批次会自己生成。

## 3. 构建 2be69eb 的被测前端

```powershell
node "$Pkg\build-run.mjs" --run-dir "$Batch" --repo "$Repo" --commit 2be69eb
```

`build-run.mjs` 只做这些事：

1. `git archive 2be69eb admin-web shared` 到 `$Batch\source-2be69eb.tar`，解包到 `$Batch\source\`。
2. 在新 `source\admin-web\` 内建立 `node_modules` junction，复用当前仓库依赖并运行 `npm.cmd run build`。
3. 将归档源码构建出的 `草稿\admin-web-build` 复制为 `$Batch\dist-2be69eb\`。
4. 写入 `$Batch\build-info.json`，记录提交、工具版本和 9 个文件的 SHA-256（源码/归档/构建产物）。

脚本拒绝覆盖已有 `source-2be69eb.tar`、`source\`、`dist-2be69eb\` 或 `build-info.json`；若报“目标已存在”，请换全新批次。期待输出末尾包含 `distDir` 和 `buildInfo` 路径，退出码为 0。

## 4. 生成媒体与票 D 图

先在新验收目录的 `fixture/` 中生成共享媒体（PNG、Y4M 与 `manifest.json`）：

```powershell
Push-Location "$New\fixture"
node .\build-media.mjs
if ($LASTEXITCODE -ne 0) { throw '媒体生成失败' }
Pop-Location
```

生成物在 `$New\fixture\media\`（`png\`、`*.y4m`、`manifest.json`、`plan.json`），都是虚构测试材料。可选夹具自检：`node .\selftest.mjs`（只使用自己的回环端口和浏览器，不连业务后端）；它不是正式验收必需步骤。

再生成两支线自用的票 D 图片（共享媒体只有 A/B/C）：

```powershell
Push-Location "$Batch\qr-mainline"
node .\prepare-media.mjs
Pop-Location

Push-Location "$Batch\lifecycle-network"
node .\make-d-media.mjs
Pop-Location
```

## 5. 检查端口

两份最终脚本分别固定使用 `127.0.0.1:18131`（二维码主线）和 `127.0.0.1:18132`（生命周期与网络）。运行前确认两者空闲：

```powershell
$busy = Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
  Where-Object { $_.LocalPort -in 18131,18132 }
$busy | Select-Object LocalAddress,LocalPort,OwningProcess
```

有输出就停止，不要结束其他任务的进程；等端口空闲或换时间后再跑。**不要复用其他会话的端口或服务，也不要连接真实后端/数据库。**

## 6. 执行与停止

### 6.1 二维码主线（18131）

```powershell
Push-Location "$Batch\qr-mainline"

# 全量（新批次顶层为空时）
node .\run-qr-mainline.mjs

# 只跑一个用例做最小冒烟，例如 A（无码）或 B（合法单票）
node .\run-qr-mainline.mjs --cases=B

# 同批次再测必须另开输出目录，保留旧证据
node .\run-qr-mainline.mjs --batch=retest-01
Pop-Location
```

- 用例编号：`A, B, C, D, E1, E2, F, G, H, I, J`。
- 输出在 `$Batch\qr-mainline\`（`screenshots\`、`evidence\`、`results.json`）；带 `--batch=` 时在 `batches\<批次名>\`。
- 顶层 `screenshots/`、`evidence/` 非空时，脚本会拒绝覆盖；这是有意的证据保护。

### 6.2 生命周期与网络（18132）

```powershell
Push-Location "$Batch\lifecycle-network"

# 全量（A–O）
node .\run-acceptance.mjs

# 只跑一个用例（可选；--out 只改结果文件名）
node .\run-acceptance.mjs --only=A --out=results-A.json
Pop-Location
```

- 用例编号：`A–O`。
- 输出在该支线目录（`screenshots\`、`evidence\`、`results.json`）；本脚本没有 `--batch`，**每个新批次只跑一次**；要复测请复制到全新批次，不要覆盖旧 evidence。

### 6.3 正常停止

- 让命令自然退出；结束时脚本在 `finally` 中关闭浏览器 fixture 和 mock server。
- 退出后检查：

```powershell
Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
  Where-Object { $_.LocalPort -in 18131,18132 } |
  Select-Object LocalPort,OwningProcess

Get-CimInstance Win32_Process -Filter "Name='chrome.exe'" |
  Where-Object { $_.CommandLine -match 'qr2be|life2be' } |
  Select-Object ProcessId,CommandLine
```

两者都应为空；没有输出就表示本支线的 mock/浏览器已停止。若 `qr2be`/`life2be` 是你另一个旧会话的进程，不要动它。

### 6.4 中断时的停止

1. 在运行窗口按 `Ctrl+C`，等待进程退出。
2. 重新执行 6.3 的端口与进程检查。
3. 如仍有占用，先用 `Get-CimInstance Win32_Process -Filter "ProcessId=<PID>" | Select-Object ProcessId,Name,CommandLine` 核对它确实是本次新批次启动的 mock/node 或 Chromium；只结束核对过的自己启动的 PID，不按端口盲杀，不终止其他任务。
4. 不要为了“清理”删除旧目录、旧证据或旧批次；若确认要删除本次新生成的文件，按 Windows 回收站流程另行处理。

## 7. 与正式验收的一致性

最终脚本与 2be69eb 正式验收运行的文件 SHA-256 一致（复制未改动断言）：

| 文件 | SHA-256 |
| --- | --- |
| `qr-mainline/run-qr-mainline.mjs` | `3D15910D0218C92646A3A48E836FACA70032BEE2CA284034A46F6F3B1D9F238A` |
| `qr-mainline/prepare-media.mjs` | `8C7AB43CA8282245D1FA3CAE2D26BF8BFBA1AC1EAB4FBDC1E4F6088BBFEEB306` |
| `lifecycle-network/run-acceptance.mjs` | `5BF71BF877648EE39387442C57AD6DAFD5EE1FF865CF7AB5D66E05E3E33D3D0C` |
| `lifecycle-network/make-d-media.mjs` | `F2E47EC9EF85E49FB9B23F992F7D462AD53E83DA0F8AD0A1260B4460B65103AF` |
| `harness/mock-server.mjs` | `4326DD6C1133D693E0A70329B885A7C1766A038A0395C3E11BC13F743E3AD5BC` |
| `fixture/camera-fixture.mjs` | `89647EA5DE48CD753294171E290F076992837825706ECBA534356BEC1B6A2843` |
| `fixture/request-ledger.mjs` | `0522787266BED3B1075380F3F0C0F1B1883D7F50F058C008013B6730E475D297` |
| `fixture/build-media.mjs` | `248D3FD6CD7F88098F79EA36285803E1FB9A8E34D81D727DEC4F500E5F13F834` |
| `fixture/compose_media.py` | `BEA5459F8DB04F2C4E8EF6737ED5D01587CC962AE9F889C3063990DF3F4796C2` |
| `fixture/selftest.mjs` | `9E9CFCBFAAB9E1E0EF11625B13C06A0020E2B2A30CEA0D730836D8EBB6B5AD94` |
| `fixture/probe.html` | `818DD496FCD4CD648D0D6EB802C5CF4520B6E89492DE2FDE22A3815F4C1050F7` |
| `build-run.mjs`（本轮新增入口，不是正式断言脚本） | `18DE47F242337041CEFB6AB34BC0285BBC1B50A75AF3BB4AFDFD92FCFF29F175` |

媒体生成脚本只生成虚构票码（A–H）的二维码和 Y4M；`harness/mock-server.mjs` 所有账号/口令/票码都是本轮 mock 专用虚构值，不接触真实后端或真实票码。

## 8. 边界与注意

- 模拟相机（Chromium 假设备或 canvas shim）只验证页面/接口逻辑，**不是真实 T10**；真实手机亮码与真实摄像头由用户稍后现场验。
- 新批次重跑不会自动生成两份 Markdown 报告；报告是正式验收时由测试支线写的。新批次会有自己的 `results.json`、`evidence/`、`screenshots/`。
- `build-run.mjs` 只构建；不运行测试。正式验收请保持原有 26 个用例和 475 条断言；日常冒烟可用 `--cases=B` 或 `--only=A`，不要误用冒烟结果替代正式全量。
- 旧批次 `草稿/M5.5/核销台验收/run-2be69eb/` 的源码包、构建、媒体、截图和全部证据保持不变。
- 本目录只放源码；运行后生成的 `.profiles`、媒体、构建和证据都在新批次/新验收目录内，不应复制回本目录。

## 9. 归档验证（本轮已做，未重复 26 条）

- 本目录所有 `.mjs` 已通过 `node --check`；`compose_media.py` 已通过语法检查（未留下 `__pycache__`）。
- 按第 2–5 节在全新验收目录 `草稿/M5.5/checker-replay-20261220-01/batch-01/` 复制源码、独立构建 2be69eb、生成媒体（7 张 PNG、8 个 Y4M）和两张票 D 图；`build-run.mjs` 成功生成 `dist-2be69eb/`、`source-2be69eb.tar` 和 9 项指纹的 `build-info.json`。
- 仅做定向验证，不重跑 26 条：二维码主线 `--cases=B` 得 **1/1 用例、33/33 断言**；生命周期网络 `--only=A` 得 **1/1 用例、13/13 断言**，且生命周期脚本的构建指纹 9/9 匹配。
- 正式 26/26、475/475 的结论仍来自 `run-2be69eb/`；本轮归档不重跑、不修改正式证据，验证批次只写在新验收目录内。
- 另外：`build-run.mjs` 在第一次成功构建后只把 `npm -v` 的查询改成与构建相同的 `cmd.exe` 调用以消除 Node 弃用警告，随后通过 `node --check`；构建步骤没有变化。
