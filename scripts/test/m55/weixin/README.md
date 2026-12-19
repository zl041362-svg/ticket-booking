# M5.5 微信票面逻辑测试（正式入口）

`check-m55-ticket.cjs` 是 2026-12-20 在业务提交 `2be69eb` 上跑出 **35/35（`--strict`，0 SKIP；7 个人工项待条件）** 的同一脚本。它加载真实 `weixing/src` 页面脚本与共享模块，只模拟时钟、定时器、uni、网络、网络状态监听和 canvas；不连接后端/数据库，不启动微信 IDE。

## 位置与默认路径

脚本位于 `scripts/test/m55/weixin/`，默认从脚本目录向上四级取仓库根（`weixin → m55 → test → scripts → 仓库`）。可用环境变量 `TICKET_M55_REPO` 指向模拟仓库根验证路径：

```powershell
# 仓库根执行
node .\scripts\test\m55\weixin\check-m55-ticket.cjs --list
node .\scripts\test\m55\weixin\check-m55-ticket.cjs --case XT-01
node .\scripts\test\m55\weixin\check-m55-ticket.cjs --strict
$env:TICKET_M55_REPO = 'C:\path\to\repo'; node .\scripts\test\m55\weixin\check-m55-ticket.cjs --case XT-01
```

## 证据输出

- **不传 `--out`：只输出控制台，不创建结果文件。**
- `--out` 只能指向仓库 `草稿/` 内，相对路径按当前工作目录解析；不在草稿内会退出 2。
- 给一个**已存在的目录**，或路径以 `/`、`\` 结尾：在该目录生成 `m55-<UTC时间>.json`。
- 给一个**新文件**：写入该文件（父目录自动创建）。
- 给一个**已存在的文件**：拒绝覆盖并退出 2；脚本不会删除任何文件。

```powershell
# 仓库根执行；目标目录需已存在，或用末尾 / 表示按目录处理，不改已有证据
node .\scripts\test\m55\weixin\check-m55-ticket.cjs --strict `
  --out "草稿/M5.5/<批次>/weixin/"

# 也可指定草稿内的完整新文件
node .\scripts\test\m55\weixin\check-m55-ticket.cjs --out `
  "草稿\M5.5\<批次>\weixin\M55-<时间>.json"
```

退出码：0 通过（默认允许 SKIP；`--strict` 时 SKIP 也为非零）；1 有 FAIL；2 参数/环境/路径错误。人工项 `XT-M01…M07` 只能由真机/真实服务完成，脚本不会执行。

已归档的原始证据仍在会话草稿 `草稿/M5.5/双端票面验收/weixin/证据/`，本正式入口不会改写它们。测试细节与未执行项见该目录的 `正式测试摘要.md`。
