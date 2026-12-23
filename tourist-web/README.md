# 山水行 · 游客购票网站

支持电脑和手机浏览器的游客购票客户端，采用 Vue 3 与 Vite。网站与微信小程序使用同一游客账号及后端票务服务，订单、电子票、退票和各类通知实时查询统一业务状态。

## 启动

依赖 Node.js 20.19+ 或 22.12+。在项目根目录按[项目说明](../README.md)启动后端，然后执行：

```powershell
npm.cmd --prefix tourist-web ci --prefer-offline
$env:TICKET_API_ORIGIN = 'http://127.0.0.1:8080'
npm.cmd --prefix tourist-web run dev
```

开发地址为 http://127.0.0.1:5174/。依赖已准备且与锁文件匹配时可直接启动。如需生产构建和预览：

```powershell
npm.cmd --prefix tourist-web run build
npm.cmd --prefix tourist-web run preview
```

预览地址为 http://127.0.0.1:4179/，构建产物位于 `草稿/tourist-web-build`。线上或局域网部署使用可达的静态站点，将 `/api/` 原路径代理至对应后端，透传授权请求头和响应时间。私有请求禁止缓存，推荐使用 HTTPS。

## 页面

| 路由 | 功能 |
| --- | --- |
| `#/` | 景点检索、日期、排序、价格和余票 |
| `#/attraction/{code}?date=YYYY-MM-DD` | 相册、场次、票种、预订及餐饮住宿推荐 |
| `#/login`、`#/confirm` | 账号登录注册、确认交易及原请求恢复 |
| `#/orders`、`#/order/{orderNo}` | 本人订单、模拟支付、取消、退票及周边推荐 |
| `#/tickets`、`#/ticket/{orderNo}` | 电子票列表、逐票切换、二维码及有效性状态 |
| `#/messages` | 未读通知、消息详情及关联订单、电子票 |

每个浏览器标签页维护独立会话，换号或退出时处理本账户待办。购票价格、余额及电子票有效性由后端事务与服务端时间确定；网络中断后可以查询原结果并按同一请求标识恢复。闭园、票失效和退票冻结时票面按服务端状态更新。

模拟支付和退款不会发生真实扣款。周边推荐需要后端配置固定样例或授权高德服务，详细说明见[交付说明](../docs/交付说明.md)。

## 验收

本端生产构建由 `.\scripts\Verify-Delivery.ps1 -Scope build` 覆盖（产物 `草稿/tourist-web-build`）。游客票面 Chromium 专项见[游客票面测试](../scripts/internal/test/m55/web/README.md)，脚本参数与输出见[验收脚本说明](../scripts/README.md)，验收结果见[交付说明](../docs/交付说明.md)第 6 节。
