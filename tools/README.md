# tools — 验收脚本

这些都是**可直接跑**的脚本，用来自证"服务真的通了"。全部只依赖 Node.js 内置模块（没有 npm 包），
默认都走网关 `http://127.0.0.1:8088`。

| 脚本 | 需要先起哪些服务 | 校验内容 |
|---|---|---|
| `accept-final.js` | gateway + 全部 9 个 lab 服务 | 10 个短路径 302、`/nope` 404、9 个页面 200、10 个模块状态接口、netty 两条裸 TCP |
| `accept-labs.js` | gateway + lab-redis + lab-mq | Redis 四个实验（key 设计 / Lua 超卖对照 / pipeline / 延迟队列）+ MQ 六个实验 |
| `accept-labs2.js` | gateway + lab-distributed + lab-web + lab-spring + lab-ops | 分布式六实验、HTTP/SSE 六实验、Spring 六实验、可观测六实验 |
| `accept-labs3.js` | gateway + lab-auth + lab-ai + lab-netty | RBAC 10 项（含缓存污染回归）、AI 工具调用与会话记忆、Netty 6 项 |
| `verify-doc2.js` | 不需要服务 | `docs/LEARNING.md` 结构校验（BOM / U+FFFD / 围栏 / 表格列数 / 章号 / TOC 锚点 / 题号唯一） |
| `verify-readme.js` | 不需要服务 | `README.md` 结构校验（中文数字章号 / 表格列数 / 内部锚点 / 相对链接存在性） |

## 典型用法

```bat
rem 1. 起中间件（MySQL + Redis + Nacos）
start-middleware.bat

rem 2. 按组起服务（本机 15.9G 内存，10 个可执行服务不能同时起）
run.bat all        rem 或者 auth / netty / ai / data / http / lab

rem 3. 跑验收
node tools\accept-final.js
node tools\accept-labs.js
node tools\accept-labs2.js
node tools\accept-labs3.js

rem 4. 校验文档（不需要服务）
node tools\verify-doc2.js
node tools\verify-readme.js
```

## 两个写断言时容易踩的坑

1. **lab 的 `/auth/state` 响应把状态放在 `data` 里**（`success` 在顶层），探针不要只看 HTTP 200，要看 `data.service` 是否等于服务名。
2. **`/auth/me` 的响应是 `data.{userId,...,perms,...}` 平铺的**，不是 `data.user.perms`。
   （只有 `POST /auth/login` 才是 `data.user.xxx`。）
