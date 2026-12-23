# 核销台模拟相机与浏览器验收

本专项使用真实 Chromium、模拟摄像头与受控 HTTP 接口，验证管理后台的二维码解码、票码预检、核销确认、权限拒绝、相机生命周期、网络故障与原请求恢复。二维码主线 11 项、生命周期和网络 15 项，共 26 项。真实后端的核销与票务一致性由 [HTTP 核销验收](../README.md) 检查；实体设备结果见项目交付报告。

## 环境

- Node.js（验收使用 Node 24）、npm、Git、Windows tar。
- `admin-web/` 已按本项目锁文件准备依赖，含 Vue、Vite 和 zxing-wasm。
- Playwright Core 与 Chromium，可设置 `M55_PLAYWRIGHT_CORE`、`M55_CHROME` 指向已安装的工具。
- Python 及 Pillow、numpy 用于生成测试媒体，可通过 `M55_PYTHON` 指定解释器。

脚本及媒体夹具在本目录，运行期的构建、截图、请求账本及结果写入 `草稿/` 中的新批次。运行前确定测试端口 18131、18132 空闲。

## 1. 准备验收批次

从项目根目录运行。脚本需要可识别的 Git 源码快照来计算构建指纹；以下命令针对当前工程创建一个独立测试快照，因此即使项目通过压缩包获得也能构建。快照和所有依赖链接位于本轮草稿。

```powershell
$Repo = (Get-Location).Path
$Pkg = Join-Path $Repo 'scripts/internal/test/m55/checker'
$New = Join-Path $Repo ('草稿/M5.5/checker-' + (Get-Date -Format 'yyyyMMdd-HHmmssfff'))
$Batch = Join-Path $New 'batch-01'
$Snapshot = Join-Path $New 'snapshot'
if (Test-Path -LiteralPath $New) { throw '批次目录已存在' }
New-Item -ItemType Directory -Force -Path $New, $Batch, "$Snapshot/admin-web", "$Batch/harness", "$Batch/qr-mainline", "$Batch/lifecycle-network" | Out-Null

# 只快照当前管理后台与共享源码，不复制 node_modules。
foreach ($name in 'src','public','index.html','vite.config.js','package.json','package-lock.json') {
    Copy-Item -LiteralPath (Join-Path $Repo "admin-web/$name") -Destination "$Snapshot/admin-web" -Recurse
}
Copy-Item -LiteralPath (Join-Path $Repo 'shared') -Destination $Snapshot -Recurse
git -C $Snapshot init --quiet
git -C $Snapshot add -- admin-web shared
git -C $Snapshot -c user.name='Acceptance' -c user.email='acceptance@example.invalid' commit --quiet -m 'Current application acceptance snapshot'
if ($LASTEXITCODE -ne 0) { throw '源码快照创建失败' }
New-Item -ItemType Junction -Path "$Snapshot/admin-web/node_modules" -Target (Join-Path $Repo 'admin-web/node_modules') | Out-Null

Copy-Item -LiteralPath "$Pkg/fixture" -Destination $New -Recurse
Copy-Item -Path "$Pkg/harness/*" -Destination "$Batch/harness" -Recurse
Copy-Item -Path "$Pkg/qr-mainline/*" -Destination "$Batch/qr-mainline" -Recurse
Copy-Item -Path "$Pkg/lifecycle-network/*" -Destination "$Batch/lifecycle-network" -Recurse
$env:TICKET_REPO = $Repo
node "$Pkg/build-run.mjs" --run-dir "$Batch" --repo "$Snapshot" --commit HEAD
```

构建脚本归档快照源码，使用锁定依赖独立构建，并生成 `build-info.json` 记录实际提交和文件 SHA-256。`source-2be69eb.tar`、`dist-2be69eb/` 为测试工具沿用的产物文件名；被测版本由 `build-info.json` 的实际提交和文件指纹认定。

## 2. 生成媒体夹具

```powershell
Push-Location "$New/fixture"
node .\build-media.mjs
Pop-Location

Push-Location "$Batch/qr-mainline"
node .\prepare-media.mjs
Pop-Location

Push-Location "$Batch/lifecycle-network"
node .\make-d-media.mjs
Pop-Location
```

测试图片、Y4M 视频和二维码均由夹具生成。`fixture/selftest.mjs` 可用于单独验证模拟相机准备情况。

## 3. 执行用例

```powershell
$busy = Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
    Where-Object { $_.LocalPort -in 18131,18132 }
if ($busy) { throw '专项测试端口已占用' }

Push-Location "$Batch/qr-mainline"
node .\run-qr-mainline.mjs
Pop-Location

Push-Location "$Batch/lifecycle-network"
node .\run-acceptance.mjs
Pop-Location
```

二维码主线可传 `--cases=B` 定向测试，生命周期脚本可传 `--only=A`。两支线独立输出 `results.json`、`screenshots/` 和 `evidence/`。复验时建立新批次，避免覆盖已完成的证据。

脚本正常结束后关闭测试浏览器及 mock 服务，核对 18131、18132 已释放。若执行中断，只处理经进程归属核对确属本批次的残留服务。

## 验收结果

联合验收已完成模拟相机 26 项、真实 HTTP 核销 74 项，以及实体摄像头双票逐票核销。模拟相机使用虚构票码与受控接口，设备实测及业务一致性的详细口径见 [交付说明](../../../../../docs/交付说明.md)。
