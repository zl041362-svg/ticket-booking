# 微信游客购票小程序

基于 uni-app 与 Vue 3，编译目标 `mp-weixin`。微信小程序与游客网站共享账号、订单、余票、支付、电子票、退票和消息服务。支持景点检索及图册、日历查票、模拟支付、取消及整单退票、餐饮住宿推荐、闭园与恢复状态。

## 目录

```text
weixing/
├── package.json
├── package-lock.json
├── vite.config.js
├── index.html
└── src/
    ├── main.js
    ├── App.vue
    ├── pages.json
    ├── manifest.json
    ├── api/          接口请求
    ├── components/   账号、预订、票面及周边组件
    ├── config/       后端地址
    ├── pages/        景点、场次、订单、电子票和消息
    ├── services/     会话、交易及请求恢复
    ├── styles/
    └── utils/        时间与二维码工具
```

## 本机编译

安装 Node.js 及微信开发者工具，启动项目后端。从项目根目录执行：

```powershell
.\scripts\Build-WeChat.ps1 -ApiOrigin 'http://127.0.0.1:8080'
```

脚本根据微信端锁文件准备或复用依赖，生成独立的 `草稿/weixing-build/runs/<批次>/mp-weixin`，将打印的目录导入微信开发者工具。以上配置用于本机模拟器。

## 手机预览

电脑和手机需能够访问同一个演示服务。按[数据库与配置](../docs/交付说明.md#4-数据库与配置)准备独立演示库，然后替换以下示例中的网卡地址。

```powershell
.\scripts\Start-Local.ps1 -Profile demo -LanAddress 192.168.1.20
```

在另一终端确认 `http://192.168.1.20:8080/actuator/health` 可访问，执行：

```powershell
$appId = Read-Host '输入已授权的微信小程序 AppID'
.\scripts\Build-WeChat.ps1 -AppId $appId -ApiOrigin 'http://192.168.1.20:8080'
```

在微信开发者工具导入产物，点击「预览」，用手机微信扫码。若局域网 HTTP 被微信请求域名校验拦截，可按微信开发联调设置开启调试；正式部署使用已配置的合法 HTTPS 域名。

## 游客交易

1. 选择景点、游玩日期、场次和票种。
2. 注册或登录游客账号，确认订单并模拟支付。
3. 在「我的订单」查单，在电子票页面逐张切换二维码。
4. 可换到游客网站登录相同账号接续订单，符合条件时申请整单退票。

发生断网或提交响应不明时，先查询原订单，明确未找到后才按原请求重试。小程序会话保存有效期及服务地址等信息，密码不写入会话存储。电子票是否允许出示与核销依后端状态和入园时段判断。

## 验收

- 编译：`.\scripts\Verify-Delivery.ps1 -Scope build -WeChat -AppId <AppID>`（或单独执行 `.\scripts\Build-WeChat.ps1`）。
- 页面逻辑：统一验收的 `-Scope checks` 已包含 `scripts/internal/test/m55/weixin/check-m55-ticket.cjs --strict`，说明见[票面逻辑验收](../scripts/internal/test/m55/weixin/README.md)。
- 手机真机与其余验收指标见[交付说明](../docs/交付说明.md)第 6 节；各脚本参数与输出见[验收脚本说明](../scripts/README.md)。
