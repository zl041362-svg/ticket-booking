# 游客购票网站

使用 Vue 3 和 Vite，开发端口为 5174，构建预览端口为 4179。项目使用自己的依赖锁文件，共用仓库中的接口约定。

```powershell
Set-Location tourist-web
npm.cmd ci --prefer-offline
npm.cmd run dev
npm.cmd run build
npm.cmd run preview
```

开发及预览环境的 `/api/` 请求代理到后端，默认地址是 `http://127.0.0.1:8080`。需要覆盖时设置 `TICKET_API_ORIGIN`。构建产物位于仓库的 `草稿/tourist-web-build/`。

`src/views` 存放页面，`src/styles` 存放基础样式。接口、路由、会话和公共组件随 M5.3 业务开发加入。当前首页用于验证开发入口和构建链路。
