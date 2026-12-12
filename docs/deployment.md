# 部署到单台云主机

示例以 Ubuntu 24.04 x86_64、Docker Engine 和 Compose v2.24.4 或更高版本为基础。2 核 4 GB 可作为小流量演示的起点，实际时延和内存用量以目标实例的测试结果为准。部署前准备域名并将 DNS 指向实例公网 IP。使用中国内地实例绑定域名时，先按云平台要求完成备案。 [腾讯云轻量应用服务器备案](https://cloud.tencent.com/document/product/1207/45756) · [Docker Engine Ubuntu 安装](https://docs.docker.com/engine/install/ubuntu/)

## 1. 配置域名、SSH 和 OAuth2

- 云防火墙放行 TCP `80`、`443`。SSH `22` 仅允许管理端来源地址，并用 SSH 密钥登录。Chroma `8000`、Ollama `11434` 和应用 `8080` 由 Compose 网络内部访问。
- 在 GitHub 注册 OAuth App，将首页设为 `https://你的域名`，回调设为 `https://你的域名/login/oauth2/code/github`。复制 Client ID、Client Secret 和允许登录的数字用户 ID。 [GitHub OAuth App 注册说明](https://docs.github.com/en/apps/oauth-apps/building-oauth-apps/creating-an-oauth-app)

## 2. 启动服务

```bash
git clone https://github.com/mykonastra/AI-Knowledge-Bot.git
cd AI-Knowledge-Bot
umask 077
cp .env.production.example .env
${EDITOR:-nano} .env
```

在 `.env` 中填写 `KB_DOMAIN`、`KB_ALLOWED_GITHUB_IDS`、`GITHUB_OAUTH_CLIENT_ID` 和 `GITHUB_OAUTH_CLIENT_SECRET`。`KB_DEMO_ENABLED=false` 是云端默认值。需要展示随项目提供的虚构运维手册时，可设为 `true`。一个实例同时只处理一个推理或索引任务，繁忙时返回提示。

```bash
docker compose -f compose.yml -f compose.production.yml config --quiet
docker compose -f compose.yml -f compose.production.yml up -d --build
docker compose -f compose.yml -f compose.production.yml ps
```

Caddy 在应用就绪后启动，并为已解析的域名自动申请证书。`chroma-data` 持久化索引与文本，`ollama-models` 保存模型。更换嵌入模型会启用新集合，需要向该集合重新导入私有文档。旧集合仍保留在原数据卷。 [Caddy 自动 HTTPS](https://caddyserver.com/docs/automatic-https)

## 3. 验收

从云主机之外打开 `https://你的域名/` 并获取 `https://你的域名/healthz`，确认 HTTPS 有效且健康接口返回 `{"status":"up"}`。登录后上传一份可公开用于验收的文档，提问并核对引用、测试资料不足的情况，再用退出登录的会话访问私有 API，预期返回 `401`。如启用演示，在有 Node.js 20+ 的外部机器也可运行 `node check/smoke.mjs https://你的域名` 检查流式问答。

更新时拉取目标版本后重复 `up -d --build`。保留数据卷，并按需做宿主机级备份。GitHub OAuth 配置、真实私有文档和生产密钥记录保存在部署环境中。
