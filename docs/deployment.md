# 部署到单台云主机

示例以 Ubuntu 24.04 x86_64、Docker Engine 和 Compose v2.24.4 或更高版本为基础。2 核 4 GB 可作为小流量演示的起点，实际时延和内存用量以目标实例的测试结果为准。部署前准备域名并将 DNS 指向实例公网 IP。使用中国内地实例绑定域名时，先按云平台要求完成备案。 [腾讯云轻量应用服务器备案](https://cloud.tencent.com/document/product/1207/45756) · [Docker Engine Ubuntu 安装](https://docs.docker.com/engine/install/ubuntu/)

## 1. 配置域名、SSH 和 OAuth2

- 云防火墙放行 TCP `80`、`443`。SSH `22` 仅允许管理端来源地址，并用 SSH 密钥登录。Chroma `8000`、Ollama `11434` 和应用 `8080` 由 Compose 网络内部访问。
- 在 GitHub 注册 OAuth App，将首页设为 `https://你的域名`，回调设为 `https://你的域名/login/oauth2/code/github`。复制 Client ID、Client Secret 和允许登录的数字用户 ID。 [GitHub OAuth App 注册说明](https://docs.github.com/en/apps/oauth-apps/building-oauth-apps/creating-an-oauth-app)

HTTPS 网关、推理服务和索引服务使用独立的 Compose 网络。Chroma 所在的内部网络只有应用和索引容器，应用向 Chroma 写入预先计算好的向量。 [Docker 内部网络](https://docs.docker.com/compose/how-tos/networking/#internal-networks)

当前部署使用独立 Chroma 容器。若更换成 Python 自托管服务，应单独核对该发行版的安全公告，并继续通过应用层访问索引。 [ChromaDB Python 服务安全公告](https://github.com/advisories/GHSA-f4j7-r4q5-qw2c)

## 2. 启动服务

```bash
git clone https://github.com/mykonastra/AI-Knowledge-Bot.git
cd AI-Knowledge-Bot
umask 077
cp .env.production.example .env
${EDITOR:-nano} .env
```

在 `.env` 中填写 `KB_DOMAIN`、`KB_ALLOWED_GITHUB_IDS`、`GITHUB_OAUTH_CLIENT_ID` 和 `GITHUB_OAUTH_CLIENT_SECRET`。`KB_DEMO_ENABLED=false` 是云端默认值。需要展示随项目提供的虚构运维手册时，可设为 `true`。嵌入和生成共用一个推理并发额度，索引写入单独串行。

云端默认保留一个 Ollama 模型，每个请求使用两个模型线程。内存充足时，可将 `KB_MODEL_SLOTS` 设为 `2`，同时保留嵌入与生成模型。`KB_MODEL_THREADS` 控制线程数，`KB_MODEL_KEEP_ALIVE` 控制空闲后卸载的时间。`ollama-models` 只拉取本机缺失的模型。 [Ollama 的模型并发与内存说明](https://docs.ollama.com/faq)

```bash
docker compose -f compose.yml -f compose.production.yml config --quiet
docker compose -f compose.yml -f compose.production.yml up -d --build
docker compose -f compose.yml -f compose.production.yml ps
```

Caddy 在应用的索引探针 `/readyz` 返回 200 后启动，并为已解析的域名自动申请证书。Ollama 初始化独立运行。只要 Chroma 可达，仍可浏览和精确查找已收录的原文。`/healthz` 还会检查所需模型是否已拉取，以及启用演示时资料是否已收录。 [Docker Compose 启动顺序](https://docs.docker.com/compose/how-tos/startup-order/) · [Caddy 自动 HTTPS](https://caddyserver.com/docs/automatic-https)

若模型准备任务报错，查看 `docker compose -f compose.yml -f compose.production.yml logs ollama-models`。Ollama 恢复后，可用 `docker compose -f compose.yml -f compose.production.yml up -d --no-deps ollama-models` 重试缺失模型的下载。启用演示时，应用会自动重试收录，无需重启。

`chroma-data` 持久化索引与文本，`ollama-models` 保存模型。更换嵌入模型会启用新集合，需要向该集合重新导入私有文档。旧集合仍保留在原数据卷。

## 3. 验收

从云主机之外打开 `https://你的域名/` 并检查 `/readyz` 与 `/healthz`，确认 HTTPS 有效且两个端点均返回 200。登录后上传一份可公开用于验收的文档，提问并核对引用、测试资料不足的情况，再用退出登录的会话访问私有 API，预期返回 `401`。如启用演示，在有 Node.js 20+ 的外部机器可运行 `node check/smoke.mjs https://你的域名` 和 `node check/evaluate.mjs https://你的域名`，核对流式问答和固定样例。

用一对同名测试文档验收版本切换。新版勾选 **上传至归档**，预览时核对其内容，精确查找应仍返回旧版。执行 **替换在用版本** 后，精确查找应返回新版，旧版在归档中可读。用归档的旧版再次替换，确认检索恢复到原结果。

打开测试文档，展开 **目录与文内查找** 核对小节、PDF 页码和原句高亮。从另一个会话归档同一文件，再返回原阅读器翻页，核对文档标题与片段内容。

如旧 Word 索引包含试行或已撤销的表格内容，可用同一 DOCX 原件勾选 **上传至归档** 和 **重新提取 Word 文件**。预览候选版确认现行规则后，再执行版本替换并复核原文检索结果。

更新时拉取目标版本后重复 `up -d --build`。持久化数据卷会随更新保留。

## 4. 备份并验证恢复

在低流量时段从项目目录运行。脚本会短暂停止应用和 Chroma，以只读方式备份现有 Chroma 容器实际挂载的数据卷，校验归档后启动先前运行的服务。恢复到外部数据卷后，仍可用同一命令备份。每个 Chroma 容器同时只能运行一次备份。归档包含文档索引和抽取文本，生成后请以私有文件保管。项目在 Git 和 Docker 构建中忽略根目录的 `backups/`。OAuth 配置及其他密钥需要单独保存。 [Docker 容器卷挂载](https://docs.docker.com/reference/cli/docker/container/run/#mount-volumes-from-container---volumes-from)

```bash
mkdir -p backups
bash deploy/backup.sh "backups/knowledge-bot-$(date +%F).tar.gz" --production
```

先将归档恢复到一个新卷，保留当前数据卷。以下命令适用于本项目刚生成的归档。

```bash
archive="$(realpath backups/knowledge-bot-2026-12-12.tar.gz)"
export KB_RESTORE_VOLUME="$(docker volume create)"
docker run --rm --network none --entrypoint tar \
  -v "$KB_RESTORE_VOLUME:/restore" -v "$archive:/archive.tar.gz:ro" \
  chromadb/chroma:1.5.9 -C /restore -xzf /archive.tar.gz
```

保存下列 Compose 覆盖文件为 `compose.restore.yml`。在验证实例读取恢复卷后，再将覆盖文件加入目标实例的启动命令。保留此覆盖文件和变量以供后续更新。

```yaml
volumes:
  chroma-data:
    external: true
    name: ${KB_RESTORE_VOLUME:?Set the restored Docker volume name}
```

```bash
docker compose -f compose.yml -f compose.production.yml -f compose.restore.yml config --quiet
docker compose -f compose.yml -f compose.production.yml -f compose.restore.yml up -d --build
```

核对现有登录账号的文档数量、文档片段和引用。保留原卷，回退时用原 Compose 文件组启动服务。 [Docker 卷备份和恢复](https://docs.docker.com/engine/storage/volumes/#back-up-restore-or-migrate-data-volumes)
