# JobPilot 下载站（Cloudflare Pages）

线上地址：<https://jobpilot-getjobs.pages.dev>

> **这份源码是补回来的。** 2026-12-08 之前这个项目是直接上传的孤儿部署，
> 源码既不在 git 里也不在本地，导致想发新版时根本没法改，只能整站覆盖——
> 而覆盖会把 `/download/*` 和 `/api/*` 的 Pages Functions 一起删掉。
> 现在源码入库了，以后按下面的流程改。

## 目录

```
public/                        静态资源，原样发布
  index.html                   首页（下载按钮 + 套餐 + 更新说明）
  guide/index.html             使用指引
  guide/jobpilot.png           图标
  manage/index.html            卡密管理后台
  robots.txt
  updates.json                 软件内自动更新的清单（客户端定时拉这个）
functions/
  _upstream.js                 /api/* 和 /admin/* 转发到卡密 Worker
  api/[[path]].js              → 卡密 Worker 的 /api/*
  admin/[[path]].js            → 卡密 Worker 的 /admin/*
  download/[[path]].js         安装包下载，从 GitHub Release 拉流转发
  manage.js                    /manage → /manage/（308）
```

## 接口是怎么来的

**安装包**：原实现从 Azure Blob 拉（响应带 `x-ms-blob-type: BlockBlob`），
那份代码已经找不回来了。核对过 GitHub Release 的资产和 Azure 上的字节数完全一致，
所以改成从 GitHub Release 服务端拉流再转发。这样做的好处是**发新版不用再手动传文件**，
只要 GitHub Release 有对应 tag 就能下。

Windows 完整版在 Release 里叫 `JobPilot-windows.zip`（不带版本号），
但对外一直用 `JobPilot-<版本>-windows.zip`，函数里做了换算。

**卡密接口**：原实现是各自硬编码一份，结果下载站显示「体验版/标准版/进阶版」，
而 Worker 的 D1 里是「试用版/标准版 Plus/进阶版 Pro」，两边对不上。
现在整体转发给 Worker，数据只有一份。

转发必须原样透传响应体（`res.body`），**不能 JSON.parse 再 stringify**：
卡密响应带 Ed25519 的 `payload` + `sig`，重新序列化会把签名搞坏。

## 发新版怎么做

1. 确认 GitHub Release 已经有对应的 tag 和资产（`v1.0.37` 之类）
2. 改版本号：

   ```bash
   ./scripts/set-version.sh 1.0.37
   ```

   脚本会改 `public/index.html` 里的下载链接和版本文案，并按 GitHub Release
   上的实际字节数和 sha256 重写 `public/updates.json`。

3. 本地预览：

   ```bash
   npm install
   npm run dev            # http://127.0.0.1:8799
   ```

4. 先发测试项目，确认没问题再发正式站：

   ```bash
   npm run deploy:preview   # jobpilot-getjobs-staging.pages.dev
   npm run deploy           # jobpilot-getjobs.pages.dev
   ```

## 注意

- 这是 **Pages** 项目，不是 Worker。部署只能用 `wrangler pages deploy`，
  用 `wrangler deploy` 会把 `public/` 当 Worker 脚本传上去。
- `functions/manage.js` 也会被 `/manage/` 命中，所以必须先判路径再跳转，
  否则 308 指向自己会变成死循环。
- 改完一定要验这几条：`/`、`/guide/`、`/manage/`、`/updates.json`、
  `/download/<包名>`（HEAD 看 content-length 对不对）、`/api/plans`
  （要有 `payload` + `sig`）、`/admin/stats`（不带密钥应返回 401 而不是 404）。
