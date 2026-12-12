# 知库 · AI-Knowledge-Bot

[![CI](https://github.com/mykonastra/AI-Knowledge-Bot/actions/workflows/ci.yml/badge.svg)](https://github.com/mykonastra/AI-Knowledge-Bot/actions/workflows/ci.yml)

知库是一款垂直领域智能知识库助手。在本地文档中提问，沿引用回到原文。项目以**软件发布与应急运维**为示例领域，能回答生产发布窗口、P1 响应时限和回滚条件，也能检索登录用户自己的文档。

**技术栈**　Java 21 · Spring Boot 3.5 · Spring AI 1.1 · Chroma · Ollama · GitHub OAuth2

![P1 故障问题的回答与右侧展开的原文引用](docs/images/grounded-answer.png)

上图来自本地运行。回答引用了《生产故障分级》中的 P1 响应小节，可以直接核对 **10 分钟内确认、每 30 分钟同步一次**的原文。

## 运行起来

需要 Docker 与 Docker Compose v2。可先给 Docker 至少 4 GB 可用内存，并预留镜像及模型的磁盘空间。首次启动会下载约 1.6 GB 的模型，可在另一个终端运行 `docker compose logs -f ollama-models` 查看进度。

```bash
git clone https://github.com/mykonastra/AI-Knowledge-Bot.git
cd AI-Knowledge-Bot
docker compose up -d --build
docker compose ps
```

待 `app` 显示 `healthy` 后打开本地工作台，点击内置示例问题。四份团队手册均为虚构资料。遇到端口冲突时，可以从 `.env.example` 复制一份 `.env` 并修改 `APP_PORT`。如同时启用 OAuth，也请同步调整 `KB_PUBLIC_ORIGIN` 和 GitHub 回调地址。 [打开本地工作台](http://localhost:8080)

<details>
<summary>查看工作台首页</summary>

![知库首页展示知识空间、运维文档、示例问题与引用面板](docs/images/workbench.png)

</details>

## 问答是怎样生成的

```mermaid
flowchart LR
    U[浏览器] -->|问题、文档与会话| A[Spring Boot]
    A <-->|OAuth2 授权码与 PKCE| G[GitHub]
    A -->|提取标题、页码与正文| P[文档切片]
    P -->|计算嵌入| E[Spring AI · Ollama 嵌入模型]
    E -->|入库向量| C[(Chroma)]
    A -->|计算问题向量| E
    A <-->|按空间及文档过滤，再检索相近片段| C
    A <-->|问题、片段及生成增量| M[Spring AI · Ollama 生成模型]
    A -->|SSE 状态、原文、增量与最终结果| U
```

| 环节 | 实现 |
| --- | --- |
| 文档入库 | Markdown 按标题、PDF 按页切片，TXT 按文本切片。每份文档一次写入向量库。相同空间内重复上传同名同内容文件会复用原索引。 |
| 私有检索 | 服务端以 GitHub 数字用户 ID 确定空间，Chroma 的查询、列举和删除均带空间过滤。公开样例空间只读。 |
| 带依据的回答 | 余弦相似度低于阈值的片段不进入模型。没有命中时直接返回资料不足。应用校验模型提交的引用编号，生成可点击的引用。改写遗漏原文中的周期性时间限定时，应用显示原文摘录。 |
| 流式体验 | 使用 POST + SSE，先显示检索依据，再送回生成增量。用户可以停止或继续核对引用。 |

默认用 `qwen3-embedding:0.6b` 计算嵌入，用 `qwen2.5:1.5b` 生成。文档文本、向量和问题由部署环境内的 Chroma 与 Ollama 处理。GitHub 用于身份验证。引用编号校验可减少无依据回答，语义正确性仍应通过原文核对。

## 开启私有空间

1. 在 [GitHub 的 Developer settings](https://github.com/settings/developers) 新建 OAuth App。本机的主页为 `http://localhost:8080`，回调为 `http://localhost:8080/login/oauth2/code/github`。
2. 从 `.env.example` 创建 `.env`，设置 `KB_OAUTH_ENABLED=true`、`GITHUB_OAUTH_CLIENT_ID` 和 `GITHUB_OAUTH_CLIENT_SECRET`，并在 `KB_ALLOWED_GITHUB_IDS` 填入逗号分隔的 GitHub 数字 ID。可在浏览器访问 `https://api.github.com/users/USERNAME`，将 `USERNAME` 替换为实际用户名后查看 `id`。
3. 执行 `docker compose up -d`，用获准账号登录并进入 **私有空间**。支持 UTF-8 `.md`、`.txt` 和含文本层的 `.pdf`。每份最多 6 MB，每空间最多 30 份。扫描版需先做文字识别。

## 验证

```bash
mvn -B -ntp verify
node check/smoke.mjs http://localhost:8080
```

Maven 测试覆盖 OAuth2 跳转与 PKCE、CSRF、账号隔离、文档解析、拒答和引用校验。第二条命令需要启动完整服务，会核对真实模型的答案、SSE 增量、指定文档检索和资料不足分支。

| 接口 | 用途 |
| --- | --- |
| `GET /healthz` | 检查 Chroma、Ollama 和模型是否就绪 |
| `GET /api/session` | 获取空间、登录状态和 CSRF 信息 |
| `GET /api/workspaces/{demo\|private}/documents` | 列出当前空间的文档 |
| `POST /api/workspaces/private/documents` | 上传文档，multipart 字段为 `file` |
| `DELETE /api/workspaces/private/documents/{id}` | 删除当前账号的文档索引 |
| `POST /api/workspaces/{demo\|private}/ask` | 接收 `{ "question": "…", "documentId": null }`，返回 SSE |

SSE 事件包括 `status`、`sources`、`token`、`replace`、`done` 与 `failure`。`token` 携带生成中的正文增量，`replace` 用带引用的正文或拒答内容替换草稿，`done` 携带结果状态及引用编号。写操作和 SSE 请求使用会话 Cookie 与 CSRF 请求头。

## 云端部署

仓库提供 [腾讯云 / 阿里云部署步骤](docs/deployment.md)，包括 Docker Compose、Caddy HTTPS、OAuth2 回调和验收命令。当前提供本地演示，待云主机开通后再发布公网地址。
