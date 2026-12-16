# learn-hub 前端

基于 Vue 3 和 Vite 的知识工作台界面，提供总览、笔记编辑、速查卡、资料库、知识库、智能体会话和代码库页面。

主要依赖包括 Element Plus、Vue Router、TipTap、Markdown 渲染组件、PDF.js 和 KaTeX。后端接口使用统一的 `/api` 前缀。

## 开发启动

使用 Node.js **22.14+**，满足当前锁文件中 Vite、PDF.js 等依赖的运行要求。在仓库根目录运行：

```powershell
cd frontend
npm ci
npm run dev
```

开发地址为 `http://localhost:5174`。完整功能需要 learn-hub 后端运行，后端启动和配置见[项目 README](../README.md)。

## 构建与预览

在 `frontend/` 目录中执行：

```powershell
npm run build
npm run preview
```

构建产物输出到 `dist/`，预览地址为 `http://localhost:4174`。`preview` 用于检查构建结果。

前端测试使用 Node.js 内置测试运行器，一次覆盖 `src/` 下各子目录的 `*.test.js`。在 `frontend/` 目录中执行：

```powershell
node --test src/*/*.test.js
```

新增子目录中的测试会自动纳入，无需修改这条命令（该 glob 由 node 自行展开，需 Node 22+）。

## 阅读器内置发音

划词菜单、原文和译文使用同一套发音功能。中文使用 Matcha，英语、日语和韩语使用 Supertonic 3。浏览器需要支持 WebAssembly SIMD、Web Worker 和 Web Audio。点击发音时，浏览器从本站加载对应语音包，在本机合成声音。选文不会发给语音服务。首次加载会稍慢。

生产构建用 `scripts/readerVoices.mjs` 获取 [sherpa-onnx v2.0.4 发布包](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.4)，校验归档和运行文件的 SHA-256，随后将约 305 MB 的运行文件打入站点。构建机需要支持 bzip2 的 tar。开发服务器在首次请求对应语音包时准备文件。Docker 构建会单独缓存语音包。

离线构建前端时，可将环境变量 `LEARNHUB_VOICE_ARCHIVES` 指向包含以下两个文件的目录。归档只需改名，保持内容不变。

| 上游归档 | 本地文件名 |
| --- | --- |
| `sherpa-onnx-wasm-simd-2.0.4-matcha-icefall-zh-en.tar.bz2` | `matcha-icefall-zh-en.tar.bz2` |
| `sherpa-onnx-wasm-simd-2.0.4-sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2` | `sherpa-onnx-supertonic-3.tar.bz2` |

分发时保留[语音包使用条款和来源](public/assets/reader-voices/NOTICE.txt)及其引用的许可证。Supertonic 3 模型使用限制见[许可全文及附件 A](public/assets/reader-voices/licenses/Supertonic-3-OpenRAIL-M.txt)。

## 接口代理与部署

[vite.config.js](vite.config.js) 配置如下：

| 模式 | 前端端口 | `/api` 代理目标 |
| --- | --- | --- |
| 开发 | `5174` | `http://localhost:18080` |
| 构建预览 | `4174` | `http://localhost:18080` |

两个模式都启用了 `strictPort`，端口占用时会报错。后端地址变化时，修改开发和预览配置中各自的代理目标。

生产部署需由 Web 服务将 `/api` 转发到后端。路由使用浏览器 history 模式，Web 服务还需将前端页面路由回退到 `index.html`，以支持直接访问或刷新子页面。

## 源码结构

```text
src/
  api/          # HTTP 请求与接口封装
  components/   # 编辑器、阅读器、知识图谱等组件
  layout/       # 工作台布局
  router/       # 页面路由与加载恢复
  utils/        # Markdown、编辑操作和知识库展示工具
  views/        # 业务页面
  main.js       # 应用入口
  style.css     # 全局样式
```

页面按路由懒加载。Element Plus 组件由 Vite 插件按需引入；新增组件后，若开发时触发依赖重新预构建，可检查 `optimizeDeps.include` 是否需要补充对应样式入口。

## 常见问题

| 现象 | 检查方向 |
| --- | --- |
| 启动时报 Node.js 版本不满足要求 | 使用 Node.js 22.14+，并对照锁文件中依赖的 `engines` 要求 |
| 端口占用 | 停止占用进程，或修改 `vite.config.js` 对应端口 |
| 页面可打开但接口失败 | 检查后端运行状态和 `/api` 代理目标 |
| 部署后刷新子页面返回 404 | 配置 history 路由回退到 `index.html` |
