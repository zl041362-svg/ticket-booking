# 管理及核销后台

景区管理与核销系统的电脑浏览器客户端，使用 Vue 3、Vite 与 zxing-wasm，所有账务、场次、权限和核销规则由统一后端校验。

## 启动与构建

先按[主项目说明](../README.md)启动后端。从项目根目录执行：

```powershell
npm.cmd --prefix admin-web ci --prefer-offline
$env:TICKET_API_ORIGIN = 'http://127.0.0.1:8080'
npm.cmd --prefix admin-web run dev
```

开发站点为 http://127.0.0.1:5173/。已经准备与锁文件匹配的依赖时可以省略 `ci`。生产构建和本地静态预览：

```powershell
npm.cmd --prefix admin-web run build
Push-Location admin-web
npm.cmd exec -- vite preview --port 4178
Pop-Location
```

默认产物为 `草稿/admin-web-build`。正式部署由静态站点托管该目录；同源 `/api/` 代理转发到后端站点。摄像头需要浏览器认可的安全上下文（本机回环或 HTTPS）及摄像头权限。

## 使用说明

| 角色 | 功能 |
| --- | --- |
| 管理员 | 景点及相册、周边参考点、场次票额、票价和票种、批量排期、订单及退款审核、公告和跟进、操作日志、经营报表与历史收盘 |
| 核销员 | 在授权景点内进行手输票码、图片解码、摄像头实时解码、预检和确认核销 |

管理员通过本机环境配置初始化，核销员由管理员创建并授权。核销失败、作废、已用、退票冻结或临时闭园等状态由服务端返回，核销结果可逐张核对。首次准备管理员与演示场次见[部署与配置](../docs/交付说明.md#4-数据库与配置)。

## 验收

本端生产构建由 `.\scripts\Verify-Delivery.ps1 -Scope build` 覆盖（产物 `草稿/admin-web-build`）。实际核销、数据库对账及设备结果记录在[交付说明](../docs/交付说明.md)第 6 节；模拟相机专项复跑见[核销台测试说明](../scripts/internal/test/m55/checker/README.md)；各脚本参数与输出见[验收脚本说明](../scripts/README.md)。
