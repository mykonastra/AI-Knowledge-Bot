# 知库 · AI-Knowledge-Bot

[![CI](https://github.com/mykonastra/AI-Knowledge-Bot/actions/workflows/ci.yml/badge.svg)](https://github.com/mykonastra/AI-Knowledge-Bot/actions/workflows/ci.yml)

知库是一款垂直领域智能知识库助手。在本地文档中提问，沿引用回到原文。项目以**软件发布与应急运维**为示例领域，能回答生产发布窗口、P1 响应时限和回滚条件，也能检索登录用户自己的文档。

**技术栈**　Java 21 · Spring Boot 3.5 · Spring AI 1.1 · Chroma · Ollama · GitHub OAuth2

![P1 故障问题的回答与右侧展开的原文引用](docs/images/grounded-answer.png)

上图来自本地运行。回答引用了《生产故障分级》中的 P1 响应小节，可以直接核对 **10 分钟内确认、每 30 分钟同步一次**的原文。

在私有空间可批量上传文件，再按文件名筛选。点击引用里的 **在文档中定位** 可以跳到对应片段，也可以把本轮问题、回答和已引用的原文一并导出为文本。

## 运行起来

需要 Docker 与 Docker Compose v2。可先给 Docker 至少 4 GB 可用内存，并预留镜像及模型的磁盘空间。首次启动会下载约 1.6 GB 的模型，后续使用已有模型。可在另一个终端运行 `docker compose logs -f ollama-models` 查看进度。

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

<details>
<summary>查看引用如何定位到文档</summary>

![读者从引用跳到生产故障分级文档，高亮 P1 故障响应片段](docs/images/document-reader.png)

</details>

## 问答是怎样生成的

```mermaid
flowchart LR
    U[浏览器] -->|问题、文档与会话| A[Spring Boot]
    A <-->|OAuth2 授权码与 PKCE| G[GitHub]
    A -->|提取标题、页码与正文| P[文档切片]
    P -->|计算嵌入| E[Spring AI · Ollama 嵌入模型]
    E -->|入库向量| C[(Chroma)]
    A -->|按空间查找问题向量| Q[短期向量缓存]
    Q -->|缓存未命中| E
    A <-->|按空间及文档过滤，再检索相近片段| C
    A <-->|问题、片段及生成增量| M[Spring AI · Ollama 生成模型]
    A -->|SSE 状态、原文、增量与最终结果| U
```

| 环节 | 实现 |
| --- | --- |
| 文档入库 | Markdown 按标题切片并保留代码块边界。PDF 一次扫描保留原页码，TXT 按文本切片。每份文档一次写入向量库，相同空间内重复上传同名同内容文件会复用原索引。 |
| 私有检索 | 服务端以 GitHub 数字用户 ID 确定空间，查询、列举、阅读与删除均带空间过滤。公开样例空间只读。 |
| 带依据的回答 | 余弦相似度低于阈值的片段不进入模型。没有命中时直接返回资料不足。应用校验引用编号，并核对回复中阿拉伯数字和周期性时间限定。发现这两类改写风险时，显示原文摘录。 |
| 流式体验 | 使用 POST + SSE，先显示检索依据，再送回生成增量。连接空闲时发送注释心跳。用户可以停止生成、定位原文或导出带引用的回答。 |

默认用 `qwen3-embedding:0.6b` 计算嵌入，用 `qwen2.5:1.5b` 生成。文档文本、向量和问题由部署环境内的 Chroma 与 Ollama 处理。GitHub 用于身份验证。引用编号校验可减少无依据回答，语义正确性仍应通过原文核对。

## 开启私有空间

1. 在 [GitHub 的 Developer settings](https://github.com/settings/developers) 新建 OAuth App。本机的主页为 `http://localhost:8080`，回调为 `http://localhost:8080/login/oauth2/code/github`。
2. 从 `.env.example` 创建 `.env`，设置 `KB_OAUTH_ENABLED=true`、`GITHUB_OAUTH_CLIENT_ID` 和 `GITHUB_OAUTH_CLIENT_SECRET`，并在 `KB_ALLOWED_GITHUB_IDS` 填入逗号分隔的 GitHub 数字 ID。可在浏览器访问 `https://api.github.com/users/USERNAME`，将 `USERNAME` 替换为实际用户名后查看 `id`。
3. 执行 `docker compose up -d`，用获准账号登录并进入 **私有空间**。支持批量选择 UTF-8 `.md`、`.txt` 和含文本层的 `.pdf`。每份最多 6 MB，每空间最多 30 份。失败文件会单独列出，已收录的文件可以继续提问。扫描 PDF 需先做文字识别。

## 性能

默认本地配置同时保留嵌入和生成模型。同一空间的重复问题可在 5 分钟内复用向量，内存缓存最多 64 条。每次提问仍在 Chroma 中检索当前可访问的文档。

在同一台 Windows 11、Docker Desktop 环境以 CPU 运行相同的三道演示请求，记录从提交到 SSE 结束的耗时。旧版测一轮，1.1 首轮在服务重启后测量，再连续测两轮取中位值。

| 请求 | 旧版一轮 | 1.1 首轮 | 1.1 预热后中位值 |
| --- | ---: | ---: | ---: |
| P1 故障响应 | 13.62 秒 | 19.12 秒 | 5.09 秒 |
| 常规发布窗口 | 12.33 秒 | 5.16 秒 | 3.68 秒 |
| 再问 P1 故障响应 | 10.87 秒 | 5.52 秒 | 5.01 秒 |

新版首个问题仍要加载模型，本次首轮耗时比旧版长。两轮预热测试的已缓存问题在 17–33 毫秒内返回检索依据。云主机的耗时以目标实例实测为准。

## 验证

```bash
mvn -B -ntp verify
node check/smoke.mjs http://localhost:8080
node check/benchmark.mjs http://localhost:8080 2
```

Maven 测试覆盖 OAuth2 跳转与 PKCE、CSRF、阅读授权、文档解析、向量缓存隔离、拒答、引用校验和存储重连。Node.js 20+ 的两条命令需要启动完整服务。冒烟测试核对真实问答与阅读接口，性能脚本记录检索依据、首字符和答复结束的时间。

| 接口 | 用途 |
| --- | --- |
| `GET /healthz` | 检查 Chroma、Ollama 和模型是否就绪 |
| `GET /api/session` | 获取空间、登录状态和 CSRF 信息 |
| `GET /api/workspaces/{demo\|private}/documents` | 列出当前空间的文档 |
| `GET /api/workspaces/{demo\|private}/documents/{id}/content` | 按顺序读取文档片段及页码或小节 |
| `POST /api/workspaces/private/documents` | 上传文档，multipart 字段为 `file` |
| `DELETE /api/workspaces/private/documents/{id}` | 删除当前账号的文档索引 |
| `POST /api/workspaces/{demo\|private}/ask` | 接收 `{ "question": "…", "documentId": null }`，返回 SSE |

SSE 事件包括 `status`、`sources`、`token`、`replace`、`done` 与 `failure`。`token` 携带生成中的正文增量，`replace` 用带引用的正文、原文摘录或拒答内容替换草稿，`done` 携带结果状态及引用编号。写操作和 SSE 请求使用会话 Cookie 与 CSRF 请求头。

## 云端部署

仓库提供单机 Docker Compose、Caddy HTTPS、OAuth2 回调、低内存配置和 Chroma 备份恢复步骤。当前提供本地演示，待云主机开通后再发布公网地址。 [腾讯云 / 阿里云部署步骤](docs/deployment.md)
