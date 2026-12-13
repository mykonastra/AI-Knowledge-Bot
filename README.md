# 知库 · AI-Knowledge-Bot

[![CI](https://github.com/mykonastra/AI-Knowledge-Bot/actions/workflows/ci.yml/badge.svg)](https://github.com/mykonastra/AI-Knowledge-Bot/actions/workflows/ci.yml)

知库是一款垂直领域智能知识库助手。在多份本地文档中提问，沿引用回到原文。项目以**软件发布与应急运维**为示例领域，能回答生产发布窗口、P1 响应时限和回滚条件，也能检索登录用户自己的文档。

**技术栈**　Java 21 · Spring Boot 4.2 · Spring AI 2.1 · Chroma · Ollama · GitHub OAuth2。 [Spring AI 2.1 发布说明](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/)

![P1 故障问题的回答与右侧展开的原文引用](docs/images/grounded-answer.png)

上图来自本地运行。回答引用了《生产故障分级》中的 P1 响应小节，可以直接核对 **10 分钟内确认、每 30 分钟同步一次**的原文。

左侧可勾选一份或多份文档，清空勾选后检索整个空间。输入框下方可选择 **问答并引用**、**仅搜原文** 或 **精确查找**。仅搜原文适合用自然语言描述线索。精确查找适合查故障编号、版本号和原句，忽略字母大小写，每页展示最多 4 段并高亮首处命中。私有空间还支持批量上传和按文件名筛选。

在另一个标签页上传、归档或删除文档后，可用列表旁的 **刷新** 同步当前空间。只要一份已勾选文档移出检索范围，输入框上方就会要求重新确认。可直接 **使用剩余文档**，或通过 **查看文档** 重新勾选、选择 **检索全部文档**。如果变化在提交或翻页时发现，页面会刷新列表，并在输入框空闲时恢复原问题和追问前文。

<details>
<summary>查看归档后的检索范围确认</summary>

![一份已选文档从另一会话归档后，精确查找停止翻页，输入框上方可确认使用剩余文档](docs/images/scope-confirmation.png)

截图使用本地 Chroma、模拟 OAuth 登录和虚构交接手册。

</details>

更新制度文件时，勾选 **上传至归档** 并上传同名新版。在 **已归档** 打开原文核对后，点击 **替换在用版本**。确认后新版进入检索范围，所选旧版同时归档。需要回滚时，打开归档的旧版并用同一操作替换当前版本。归档也可单独用于暂时移出检索范围。

私有空间的文档列表显示已用额度，按在用和归档总数计。一次刷新会读取两类文档的同一份快照，归档、恢复和版本替换后的列表与额度一同更新。

在 **仅搜原文** 中单独输入 `P1` 或 `ERR-302` 这类完整编号时，系统优先查正文索引并标出正文命中，再查小节标题和文件名。这条路径直接读取已有索引，模型离线时也能用。编号支持全角、半角和混合输入，例如 `Ｐ１` 与 `P1` 指向同一编号，`P10` 仍独立匹配。用自然语言检索多个编号时，结果会同时列出找到的片段和缺少依据的编号，导出文本也会保留这项信息。

点击命中可打开原文所在页，阅读器会保留该处高亮。展开 **目录与文内查找** 可按小节或 PDF 原页码跳转，也可以在当前文档中查找编号、标题或原句。遇到暂时读取失败时，**重试读取** 会重新打开命中片段并恢复高亮。归档文档也可在阅读器中查找，适合替换在用版本前核对内容。已知段号时可用 **跳至片段**。

<details>
<summary>查看半角输入命中原文中的全角编号</summary>

![输入半角 ERR-302 后，结果与阅读器高亮原文中的全角编号](docs/images/fullwidth-code.png)

截图来自本地 Chroma 和合成交接手册。

</details>

<details>
<summary>查看多个编号中仅部分命中的效果</summary>

![仅搜原文保留 P1 故障响应的依据，同时标出 P42 缺少依据](docs/images/search-coverage.png)

</details>

点击回答下方的 **追问** 可带上最近两条前文问题，在当前选定文档中重新检索。页面默认先显示依据和生成状态，引用校验完成后展示正文。勾选 **预览草稿** 后，可以在生成时看到带「草稿待校验」标记的文本。

问答或检索未完成时，工作台可在空白输入框恢复本轮问题和追问前文。核对范围后可直接再次提交，已写入的下一条草稿会保留。

当生成结果改变了引用中的时限、周期或数量条件时，工作台会显示带引用的原文，并标明核对结果。容量和传输速率也参与核对，支持十进制与二进制前缀、比特与字节的精确换算。 [NIST 二进制前缀](https://pml.nist.gov/cuu/Units/binary.html)

<details>
<summary>查看中文时限核对</summary>

![P1 复盘时限核对未通过后，工作台展示两个工作日内完成复盘的原文](docs/images/quantity-evidence.png)

截图使用真实 Chroma 和模拟模型。模型将原文的两个工作日改成了三个工作日。

</details>

嵌入模型繁忙或接口异常时，带有完整编号的问题可以从已有正文、标题或文件名核对依据。问答返回带引用的原文摘录，「仅搜原文」显示按编号检索的结果。本轮已检索到可用片段时，生成模型繁忙或接口中断也会显示原文摘录。工作台保留跳回原文和导出入口。

语义检索未命中、嵌入模型繁忙或暂不可用时，**仅搜原文**会在所选范围内尝试按输入的完整词句查找。命中后可高亮、定位和导出原文，结果与导出都会注明本轮按原词查找。两种查找均未命中时，页面会说明未找到原文或保留模型故障提示。

<details>
<summary>查看容量核对和语义未命中后的原词查找</summary>

![工作台展示带有 6 MiB 上限的原文摘录，并在检索结果和阅读器中高亮原词](docs/images/data-limit-and-literal-search.png)

截图使用合成手册、真实 Chroma、模拟模型和模拟登录账号。

</details>

使用 **精确查找** 或 **文内查找** 时，可用普通空格输入原文中因排版出现的换行、制表符或连续空格。高亮沿用原文格式，标点按字面匹配。

<details>
<summary>查看跨换行的原文查找</summary>

![用普通空格输入关键词，精确查找和阅读器同时高亮跨两行的原文](docs/images/wrapped-search.png)

截图使用虚构操作手册、真实 Chroma 和模拟登录账号。

</details>

<details>
<summary>查看语义检索中断时的原词查找</summary>

![模型暂不可用时，原文检索与阅读器仍高亮「执行健康检查」](docs/images/literal-search-fallback.png)

截图来自实际 Chroma 和模拟模型中断。

</details>

<details>
<summary>查看标题和文件名中的编号如何定位原文</summary>

![语义检索暂不可用时，仍从小节标题 CHG-281 和文件名 OPS-286 找到带引用的原文](docs/images/heading-evidence.png)

截图使用虚构手册和模拟登录账号，验收时模拟了嵌入接口中断。

</details>

工作台顶部的 **导出会话** 把已经完成的带引用回答、原文检索结果和对应来源一起保存为文本。单轮也可独立导出，精确查找会保存该轮当前显示的结果页。导出包含提交时所选文档，回答的引用使用 `[引用 1]` 格式，正文中原有的 `[1]` 等字面标记会原样保留。每个引用附带定位链接，阅读器也可在新标签页打开指定片段。在同一部署打开私有链接时，登录后会回到原片段，已归档文档仍按账号权限读取。

同一标签页打开另一条片段链接，或使用浏览器的后退、前进时，阅读器会定位到链接指定的位置。同一组已显示的片段可以直接定位。打开归档文档时，工作台优先使用当前文档列表确认的存放位置。

<details>
<summary>查看阅读器中的片段链接</summary>

![精确检索 P1 后，在原文阅读器中打开指定片段的链接](docs/images/passage-link.png)

</details>

## 运行起来

需要 Docker 与 Docker Compose 2.20 或更高版本。可先给 Docker 至少 4 GB 可用内存，并预留镜像及模型的磁盘空间。首次启动会下载约 1.6 GB 的模型，后续使用已有模型。可在另一个终端运行 `docker compose logs -f ollama-models` 查看进度。

```bash
git clone https://github.com/mykonastra/AI-Knowledge-Bot.git
cd AI-Knowledge-Bot
docker compose up -d --build
docker compose ps
```

待 `app` 显示 `healthy` 后即可打开工作台并访问已有索引。首次运行时，四份虚构团队手册会在嵌入模型可用后自动收录，页面会更新文档列表。看到「本地模型就绪」后，可点击内置示例体验生成式问答。遇到端口冲突时，可以从 `.env.example` 复制一份 `.env` 并修改 `APP_PORT`。如同时启用 OAuth，也请同步调整 `KB_PUBLIC_ORIGIN` 和 GitHub 回调地址。 [打开本地工作台](http://localhost:8080)

<details>
<summary>查看接续 P1 故障主题的追问</summary>

![上一轮问 P1 确认时限，追问同步频率后返回每 30 分钟一次及对应原文](docs/images/follow-up.png)

</details>

<details>
<summary>查看工作台首页</summary>

![知库首页展示知识空间、运维文档、示例问题与引用面板](docs/images/workbench.png)

</details>

<details>
<summary>查看多文档原文检索</summary>

![勾选版本发布规范与回滚手册后，原文检索同时命中发布窗口和回滚条件](docs/images/evidence-search.png)

</details>

<details>
<summary>查看故障编号的精确查找</summary>

![输入小写 p1，在生产故障分级文档中定位并标出 P1 的响应和复盘原文](docs/images/exact-search.png)

</details>

<details>
<summary>查看检索翻页与长文档阅读</summary>

![在虚构巡检手册中定位第 109 段，阅读器提供跳转并保留原文命中高亮](docs/images/reader-jump.png)

</details>

<details>
<summary>查看引用如何定位到文档</summary>

![读者从引用跳到生产故障分级文档，高亮 P1 故障响应片段](docs/images/document-reader.png)

</details>

<details>
<summary>查看归档文档内的标题和原句定位</summary>

![在已归档的发布巡检规范里查找证据快照，打开对应小节并高亮命中原句](docs/images/reader-navigation.png)

截图使用虚构巡检规范和模拟登录账号。

</details>

<details>
<summary>查看编号直查与生成失败后的原文摘录</summary>

![原文检索高亮 CHK-120，生成接口失败后仍展示带引用的 ERR-302 原文摘录](docs/images/generation-fallback.png)

截图使用虚构手册和模拟身份，测试模拟了生成接口中断。

</details>

<details>
<summary>查看文档刷新与检索范围确认</summary>

![当前所选文档从另一会话删除后，刷新列表并提示重新选择检索范围](docs/images/library-refresh.png)

</details>

<details>
<summary>查看 Word 表格定位与会话导出</summary>

![从 Word 文档检索表格单元格，带引用地回答审批时限，可导出本次会话](docs/images/word-session.png)

</details>

<details>
<summary>查看 Word 小节标题和私有空间额度</summary>

![暂存的 Word 新版中，仅写在小节标题里的复核要求可在原文中定位，左侧同时显示收录份数和在用及归档列表](docs/images/word-heading-inventory.png)

截图使用本地 Chroma、虚构手册和模拟登录账号。归档新版在替换在用版本前可预览。

</details>

<details>
<summary>查看上传审阅与同名版本切换</summary>

![核对归档新版的 45 分钟时限后，选择要替换的在用版本](docs/images/document-replacement.png)

截图使用虚构发布规范和模拟登录账号。

</details>

<details>
<summary>查看语义检索暂不可用时的编号摘录</summary>

![模拟模型服务异常时，工作台从已有 Chroma 索引返回带引用的 OPS-317 原文摘录](docs/images/embedding-fallback.png)

</details>

## 问答是怎样生成的

```mermaid
flowchart LR
    U[浏览器] -->|问题、可选前文、文档与会话| A[Spring Boot]
    A <-->|OAuth2 授权码与 PKCE| G[GitHub]
    A -->|提取标题、页码与正文| P[文档切片]
    P -->|计算嵌入| E[Spring AI · Ollama 嵌入模型]
    E -->|入库向量| C[(Chroma)]
    A -->|按空间查找问题向量| Q[短期向量缓存]
    Q -->|缓存未命中| E
    A <-->|按空间检索向量或正文，按片段更新版本状态| C
    A <-->|仅问答模式提交问题与片段| M[Spring AI · Ollama 生成模型]
    A -->|SSE 状态、依据、可选草稿与校验结果| U
```

| 环节 | 实现 |
| --- | --- |
| 文档入库 | Markdown 按文档层标题切片，识别 `#` 和下划线式标题并保留代码块。无正文也无子标题的小节以标题作为原文。PDF 保留原页码，TXT 按文本切片，Word 读取正文、标题和表格文字。每份文档一次写入向量库。 [CommonMark 标题规则](https://spec.commonmark.org/0.31.2/#setext-headings) · [WordprocessingML 文档结构](https://learn.microsoft.com/en-us/office/open-xml/word/structure-of-a-wordprocessingml-document) |
| Word 提取 | 流式提取主文档，过滤修订中删除的行和单元格。通过内置标题样式与段落大纲层级确定小节，保留无正文的末级标题原文。已有 Word 文件可用原件生成归档候选，审阅后切换。 [Word 段落大纲层级](https://learn.microsoft.com/en-us/dotnet/api/documentformat.openxml.wordprocessing.outlinelevel?view=openxml-3.0.1) · [Word 表格单元格修订](https://learn.microsoft.com/en-us/dotnet/api/documentformat.openxml.wordprocessing.celldeletion?view=openxml-3.0.1) |
| 归档与版本切换 | 私有空间在一次 Chroma 读取中获取在用与归档列表。文档可直接上传至归档，替换同名文档时在一次 Chroma 请求中更新两份文档的检索范围。原文、片段 ID 和向量随文档保留。切换后旧的精确查找游标失效。跨多个索引查询的检索若遇到版本变化，会提示重试。 [Chroma 更新记录](https://docs.trychroma.com/reference/chroma-api/record/update-records) |
| 私有检索 | 服务端以 GitHub 数字用户 ID 确定空间，查询、列举、阅读与删除均带空间过滤。联合检索用文档 ID 限定范围，并复核 Chroma 返回的归属。私有请求遇到账号已切换或登录已过期的响应时，工作台重载会话并清除旧页面上的私有内容。公开样例空间只读。 [Chroma 元数据筛选](https://docs.trychroma.com/docs/querying-collections/metadata-filtering) |
| 追问 | 用户选择承接的问答后，最多携带两个前文问题来补全省略的主题。当前问题明确指定编号时优先检索该编号。生成所引用的证据来自本轮检索。 |
| 带依据的回答 | 语义检索使用余弦相似度筛选。指定编号时，从候选片段、正文索引和文档标题中补齐依据。数值校验包括时限、周期、百分比和次数上下限，核对区间端点、单位，并区分「超过」与「为某个值时」等条件。对可识别的时刻核对工作日、每天或周末等限定。时钟窗口还会核对跨日和关联星期。发现冲突时显示带引用的原文摘录及原因。 |
| 原文检索 | 自然语言线索使用嵌入模型。完整编号直查支持全角和半角，按正文、小节标题与文件名取证。仅选一份文档且无可复用的空间目录时，只读取该文档的标签。精确查找和原词回退在 Chroma 片段内匹配连续正文，并保留原文位置。 [Chroma 全文检索](https://docs.trychroma.com/docs/querying-collections/full-text-search) · [Unicode 全角与半角字符表](https://www.unicode.org/charts/PDF/UFF00.pdf) |
| 翻页与定位 | 逐一核对显式选择的文档仍可检索。精确查找的翻页请求必须沿用原文档范围和索引版本。已选文档移出时要重新确认范围，其余索引变更可从最新结果的第一页重查。阅读器通过片段 ID 读取指定位置所在的 12 段。 [Chroma 按 ID 读取](https://docs.trychroma.com/reference/chroma-api/record/get-records) |
| 文档内导航 | 目录根据既有索引元数据聚合连续小节和 PDF 页码。文内查找仅检索当前文档的标题与正文，无需调用模型。重复使用同一查找词时会在核对文档仍可访问后复用命中位置。目标片段已显示时，浏览器直接定位。私有文档在另一会话归档或恢复后，翻页会继续读取同一 ID。 |
| 流式体验 | 使用 POST + SSE 发送检索状态和依据。工作台默认在校验后显示结果，开启草稿预览后按浏览器绘制帧更新生成文本。连接空闲时发送注释心跳。用户可以停止当前任务、定位原文或导出本轮结果。 |
| 运行状态 | 页面在前台定期更新状态，切回时立即检查。`/healthz` 异步探测依赖，复用 2 秒内的探测结果。容器使用 `/readyz` 即时检查索引。 [Spring MVC 异步响应](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html) |

默认用 `qwen3-embedding:0.6b` 计算嵌入，用 `qwen2.5:1.5b` 生成。文档文本、向量和问题由部署环境内的 Chroma 与 Ollama 处理。GitHub 用于身份验证。引用编号校验可减少无依据回答，语义正确性仍应通过原文核对。

## 开启私有空间

1. 在 [GitHub 的 Developer settings](https://github.com/settings/developers) 新建 OAuth App。本机的主页为 `http://localhost:8080`，回调为 `http://localhost:8080/login/oauth2/code/github`。
2. 从 `.env.example` 创建 `.env`，设置 `KB_OAUTH_ENABLED=true`、`GITHUB_OAUTH_CLIENT_ID` 和 `GITHUB_OAUTH_CLIENT_SECRET`，并在 `KB_ALLOWED_GITHUB_IDS` 填入逗号分隔的 GitHub 数字 ID。可在浏览器访问 `https://api.github.com/users/USERNAME`，将 `USERNAME` 替换为实际用户名后查看 `id`。
3. 执行 `docker compose up -d`，用获准账号登录并进入 **私有空间**。支持批量选择 UTF-8 `.md`、`.txt`、Word `.docx` 和含文本层的 `.pdf`。一次最多选 30 份，每份最多 6 MiB（6,291,456 字节）、72,000 个可提取字符，每空间最多收录 30 份，含已归档文档。扫描 PDF 需先做文字识别。

Word 导入会识别本地化和自定义段落样式的大纲级别，也会沿样式继承链查找大纲级别。对段落单独设置的大纲级别优先。 [Word 段落样式](https://learn.microsoft.com/en-us/office/open-xml/word/how-to-create-and-add-a-paragraph-style-to-a-word-processing-document) · [样式继承](https://learn.microsoft.com/en-us/dotnet/api/documentformat.openxml.wordprocessing.basedon?view=openxml-3.0.1) · [大纲级别](https://learn.microsoft.com/en-us/dotnet/api/documentformat.openxml.wordprocessing.outlinelevel?view=openxml-3.0.1)

Word 导入会跳过用直接格式标记为隐藏的文字，适用于正文、标题和表格中的文字。 [Word 隐藏文字属性](https://learn.microsoft.com/en-us/dotnet/api/documentformat.openxml.wordprocessing.vanish?view=openxml-3.0.1)

若旧 Word 索引收录了隐藏文字或已撤销的表格内容，遗漏了样式标题或纯标题小节，或旧 Markdown 索引遗漏了标题，勾选 **上传至归档** 和 **重新提取 Word 或 Markdown**，上传同一原件。打开 **已归档** 核对新提取的内容，再选择 **替换在用版本**。普通重复上传会复用当前所在位置的收录记录。同一原件、同一提取版本的归档重试会返回同一候选。

<details>
<summary>查看语义检索去重和 Word 归档预览</summary>

![巡检结果分别展示日常登记和回执要求，归档 Word 阅读器显示当前 10 分钟确认时限](docs/images/distinct-evidence-and-word.png)

截图使用合成文档、真实 Chroma、模拟模型和模拟登录账号。

</details>

<details>
<summary>查看 Word 样式继承生成的目录</summary>

![私有空间的归档文档列出三个小节，并定位到从上级样式继承大纲级别的回执标题](docs/images/word-style-outline.png)

截图使用合成 Word 文件、真实 Chroma 和模拟登录账号。

</details>

<details>
<summary>查看 Word 原件重新提取后的归档候选</summary>

![同一 Word 原件重新提取到归档，预览显示当前规则的 10 分钟确认时限](docs/images/word-reextraction.png)

截图使用含修订痕迹的虚构制度文件和模拟登录账号。

</details>

<details>
<summary>查看 Markdown 原件重新提取后的归档候选</summary>

![归档预览包含下划线式标题和仅写在标题里的日志保留期限](docs/images/markdown-reextraction.png)

截图使用合成运维文件、真实 Chroma 和模拟登录账号。

</details>

上传中可点 **暂停后续**，等当前文件处理完再暂停。**继续与重试** 只提交未处理或暂时失败的文件，沿用这一批文件原来的上传位置。遇到格式或大小错误，按文件提示修正后重新选择。在同一空间和同一位置重复上传同名同内容的文件会复用已有索引，模型忙时也可以取回这条收录记录。

队列保留在当前页面，切换知识空间后可返回继续。刷新页面或重新选择一批文件会清除旧队列。会话过期后请重新登录并选择未收录的文件。

<details>
<summary>查看批量上传的错误提示和重试按钮</summary>

![私有空间列出模拟的临时索引错误与文本编码错误，并显示继续与重试按钮](docs/images/upload-retry.png)

截图来自本地浏览器测试。示例注入了临时索引错误和文本编码错误。

</details>

## 性能

语义检索合并同一文档、页码和小节内正文相同的候选。若首批已达到请求上限、分数均达标且有重复，应用会再请求一次更大的候选窗口。真实 Chroma 与模拟 Ollama 对照使用了包含 10 个相同片段的文档，发送给模型的证据从 4 段降至 1 段，包含问题和证据的用户消息 JSON 从 497 字节降至 176 字节，减少约 **64.6%**。另一份文档中，重复登记段落去重后，语义检索也返回了分数较低的回执归档段落。

同一索引版本内，空间、文档范围、问题和模式相同的并发请求可共用正在进行的语义排序。使用真实 Chroma、模拟 Ollama 和同一演示索引，每轮并发提交 8 个相同的冷查询，共跑 3 轮。测试代理为向量查询加入 325 毫秒等待，使请求保持重叠。向量查询由 v2.18.0 的每轮 8 次降至 v2.19.0 的 1 次，返回的引用与 SSE 结束事件一致。

在同一份包含 160 个片段的测试文档上，连续查找 6 个不同词句，两版返回的匹配位置一致。v2.17.0 读取全文 6 次，v2.18.0 读取全文 1 次，其余请求用 Chroma 中的当前收录记录验证访问权限和版本。6 次查找的 Chroma 响应体合计由 1,357,386 字节降至 228,321 字节，减少约 **83.2%**。

同一空间内，未选文档范围的语义查询会共用正在进行的 Chroma 文档存在性检查。对照使用真实 Chroma、模拟 Ollama 和同一演示索引。每轮并发提交 8 个相同的冷查询，共跑 3 轮。预检由 v2.16.0 的每轮 8 次降至 v2.17.0 的 1 次。两版每轮均计算 1 次查询向量，并返回相同的引用和 SSE 结束事件。

用同一份 6,290,432 字节的超限 UTF-8 文本做两轮对照，每轮预热后测量 8 次。两版均报出正文超限。自解析开始统计，线程的单次累计分配从 v2.11.0 的约 18.87 MB 降至 v2.12.0 的约 169 KB。

在已打开的一组 12 个片段内切换文内查找命中时，浏览器改写的标题和正文元素从 24 个降至 4 个。

同一索引版本的小节编号检索可复用同一范围的元数据。单文档查询也能复用已缓存或正在读取的空间目录，正文按所选文档读取。在包含 4,320 个合成片段及标准演示资料的同一真实 Chroma 索引上，交替测试 v2.10.0 与 v2.11.0，各跑两轮。每轮 8 个并发请求查找只出现在小节标题中的编号。旧版每轮读取 8 次元数据，新版读取 1 次，元数据响应体从 10,747,880 字节降至 1,343,485 字节。各轮全部命中所选文档。

在同一份 Word 合成样本上，解压后的主 XML 为 6.31 MB。两版各做两轮，每轮预热后测量 8 次。解析线程单次累计分配从 v2.8.0 的约 12.69 MB 降至 v2.9.0 的约 41 KB，两版输出相同正文。

同一文档中，标题、小节和正文完全相同的片段共用一次嵌入计算，每个位置仍有自己的索引记录。在本机预热模型后，用同一份 48 段重复样本对照，嵌入输入从 48 条降到 1 条，模型调用从 3 次降到 1 次。两版都写入了 48 段。这次样本的入库耗时由 5,732 毫秒降到 220 毫秒。

在同一 P1 故障演示问题上，预热后的 SSE 响应体从草稿流式输出的 3,173 字节降为校验后输出的 921 字节，减少约 **71%**。增量事件从 66 条降到 0 条，状态、检索依据和最终结果仍分阶段送达。测量统计 UTF-8 响应体字节。

在同一份 72 段的虚构巡检手册上，从引用定位到第 55 段。v1.3.0 返回全部段落，JSON 响应体为 23,014 字节。v1.4.0 读取第 49–60 段，返回 4,012 字节，响应体减少约 **82.6%**。复测使用同一份既有索引。

在另一份 120 段的虚构手册里，两版都先打开第一组片段。定位到第 109 段时，v1.6.0 逐页读取的 9 次请求共返回 25,812 字节，v1.7.0 直接跳转的 1 次请求返回 2,897 字节。统计的是定位操作的 JSON 响应体大小。同一组里再跳到第 112 段，浏览器直接定位到已显示的内容。

在同一份虚构链路故障手册上，预热模型后依次查询 12 个此前未查询过的完整编号。v1.7.0 发出 12 次查询嵌入调用，整组耗时 1,765 毫秒。v1.8.0 直接命中正文索引，嵌入调用降至 0 次，整组耗时 144 毫秒。两版都返回了对应原文。

对同一份包含 12 份文档的列表连续发出 20 次校验请求。v1.8.0 返回的列表响应体共 42,200 字节。v1.9.0 先核对访问权限和当前文档列表，确认列表无变化时返回 `304`，这 20 次请求的响应体共 0 字节。浏览器保留当前页面里的列表与勾选状态。 [Spring MVC 条件请求](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-caching.html)

同一空间的重复问题可在 5 分钟内复用向量，缓存最多 64 条。缓存命中的语义检索和精确查找使用独立的并发额度，最多同时处理 8 个检索请求，仍从 Chroma 检索当前可访问的文档。计算嵌入和生成回答共用一个推理槽。文档解析和嵌入在索引写锁之外运行，归档、版本切换及删除可以在另一个文档等待嵌入时完成。

在同一台 Windows 11、Docker Desktop 环境以 CPU 测试。每组先预热一次，再以 8 并发发出 40 批，共 320 个请求。P95 统计成功返回原文的请求。

| 版本和模式 | 成功完成 | 繁忙提示 | 成功请求 P95 |
| --- | ---: | ---: | ---: |
| v1.2.0 仅搜原文 | 40 / 320 | 280 | 15 毫秒 |
| v1.3.0 仅搜原文 | 320 / 320 | 0 | 24 毫秒 |
| v1.3.0 精确查找 | 320 / 320 | 0 | 15 毫秒 |
| v1.4.0 精确查找 | 320 / 320 | 0 | 24 毫秒 |

v1.6.0 将同一空间内并发到达、检索文本完全相同的冷缓存请求合并为一次向量计算。每个请求仍按自己的文档范围查询 Chroma。取消单个请求会停止该请求的等待，其他请求可继续复用正在计算的向量。 [Java 21 CompletableFuture](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/CompletableFuture.html)

在同一台机器上预热模型，再跑 20 批、每批 8 个相同的语义检索请求。每批换一个此前未查询的问题。P95 只统计成功请求，两版的成功样本数量不同。

| 版本 | 成功完成 | 繁忙提示 | 成功请求 P95 |
| --- | ---: | ---: | ---: |
| v1.5.0 | 20 / 160 | 140 | 226 毫秒 |
| v1.6.0 | 160 / 160 | 0 | 290 毫秒 |

完整问答另有模型生成开销。不同问题需要各自计算向量，推理槽繁忙时可重试。

## 验证

```bash
mvn -B -ntp verify
node check/runtime.mjs target/ai-knowledge-bot-2.20.0.jar
node check/storage.mjs
node check/smoke.mjs http://localhost:8080
node check/evaluate.mjs http://localhost:8080
node check/benchmark.mjs http://localhost:8080 4 answer
node check/benchmark.mjs http://localhost:8080 4 verified
node check/benchmark.mjs http://localhost:8080 4 search
node check/lookup-load.mjs http://localhost:8080 40 8 search
node check/lookup-load.mjs http://localhost:8080 40 8 exact
node check/lookup-load.mjs http://localhost:8080 20 8 search cold
```

Maven 测试覆盖 OAuth2 跳转与 PKCE、CSRF、文档解析、向量校验与复用、索引失败重试、归档与版本切换、文内查找、范围隔离、精确翻页、SSE 分片、引用和时限校验。Node.js 20+ 的运行时检查使用 Docker 启动独立 Chroma 卷，用模拟 Ollama 验证冷启动、自动收录、模型参数、阈值校验，以及模型不可用时的原文和目录定位。备份检查用独立数据卷演练校验失败、恢复及向量检索。Windows 可把 Git for Windows 的 Bash 路径作为参数传给 `check/storage.mjs`。GitHub CI 同时运行两项检查。

冒烟和固定评估需启动完整服务并启用公开演示。评估脚本检查 11 道固定题，核对预期事实、引用、跨文档检索、高亮和资料不足时的拒答，并输出 JSON。

在 72 段的巡检样例中，测试逐页读取了全部命中，并验证了删除后的旧游标拒绝、两账号之间的隔离及浏览器翻页。文档栏、问答区和阅读器分别在桌面和 390、320 像素的窄屏下验证。

本地浏览器测试验证了上传暂停、继续、临时错误重试和会话过期后终止队列。使用模拟 OAuth 身份服务和实际 Chroma、Ollama，验证了模型忙时同一账号可重传已收录的文档，以及另一账号无法复用该索引。

v1.7.0 的本地浏览器复测覆盖长文档跳转、精确查找高亮、模拟读取失败后的重试，以及桌面和 390、320 像素布局。使用模拟 OAuth 身份服务和实际 Chroma、Ollama，验证了一个账号生成回答期间，另一个账号可删除自己的索引，前者的回答正常结束。

v1.8.0 的编号覆盖测试将相似度阈值设为 1.0，让检索通过正文索引核对编号。虚构手册中常见编号出现 24 次，稀有编号出现 1 次。联合提问时，新版找到了两种编号的依据。测试还覆盖了生成模型忙和接口返回 503 时回退到带引用原文，以及桌面和 390 像素浏览器中的编号高亮与摘录导出。

v1.9.0 使用模拟 OAuth 和实际 Chroma 验证了文档列表的条件请求与账号隔离。桌面浏览器覆盖了列表刷新、索引变化后返回首页、外部删除已选文档后的范围确认，以及 503 时保留列表和 401 时清空已显示的私有文档列表。390 像素宽的浏览器验证了刷新入口和布局。

v2.0.0 使用模拟 OAuth、实际 Chroma 与 Ollama 复测了 Word 上传、表格检索、引用问答和会话导出。用本地 Caddy HTTPS 访问演示，固定评估的 9 项全部通过。备份演练将索引恢复到独立 Chroma 卷，恢复后的 Word 片段与原索引一致，正文检索和空间过滤结果也已核对。

v2.1.0 用同名旧版和新版规程复测归档。两个版本各命中 5 段。归档旧版后，精确查找只命中新版的 5 段。恢复后再次命中 10 段，旧版原文与向量保持一致。旧游标及其他账号读取归档原文的请求均被拒绝。桌面和 390、320 像素浏览器验证了归档、预览与恢复。

v2.2.0 在实际 Chroma 索引上模拟模型服务返回 503。带编号的问答返回了带引用的摘录，「仅搜原文」返回编号命中。测试还覆盖了未知编号的拒答、跨账号范围隔离和模型恢复后同一问题的正常生成。桌面和 390、320 像素浏览器验证了降级提示与发送操作。

v2.3.0 在独立 Chroma 卷和本地 Caddy HTTPS 环境中验证了冷启动。模拟 Ollama 离线时，索引探针返回 200，完整健康接口返回 503。恢复实际模型后，无须重启应用即可收录四份演示文档，1440 和 320 像素浏览器中的列表自动更新。随后再次断开模型并重启应用，精确查找和带引用的原文摘录仍能读取已有索引。

v2.4.0 在实际 Chroma 上让每轮 8 个语义请求共用一次延迟的模拟嵌入。旧版三轮的精确查找均返回 429，新版三轮均在嵌入释放前返回匹配原文。另用模拟生成将引用中的 10 分钟改成 10 小时，新版返回了带引用的原文摘录。浏览器复测覆盖了私有登录过期、切换账号、探针短暂故障后的文档列表恢复，以及导出未命中的编号。

在同一台机器和同一份演示索引上交替测量 v2.3.0 与 v2.4.0 的热缓存原文检索。每版完成 1,440 个请求，单批 8 个并发，均无繁忙响应。三轮 p95 的中位数均为 15 毫秒。

备份演练先恢复到外部卷，收录新文档后再做备份并恢复到另一个卷。最终通过私有接口核对了新文档、归档原文和跨账号过滤。

v2.5.0 在真实 Chroma 上通过模拟模型验证了回滚阈值。若生成结果将「连续 5 分钟超过 2%」改成相反条件、包含边界的条件或省略持续时间，应用展示带引用的原文。浏览器复测覆盖了公开链接导出、新标签页打开、320 像素页面中的片段切换，以及模拟 OAuth 登录后重新定位归档内容。另一模拟账号访问同一私有链接时，两次片段请求均返回 404。

数值校验对回答和每条引用文本各做一次规范化。两次检索调度试验分别完成了每版 1,440 个热缓存请求，三轮 p95 中位数分别从 20 毫秒到 24 毫秒、从 27 毫秒到 45 毫秒。发行版采用经过并发验收的基线调度，并补充了共享嵌入完成后各请求并发检索的回归检查。最终镜像在单批 8 个并发的 1,440 个热缓存请求中全部完成，未出现繁忙响应。本次检索 p95 为 16 毫秒。

v2.6.0 使用真实 Chroma 和模拟 OAuth、Ollama 复测了同名文档升级与回滚。精确查找依次返回 30、45、30 分钟的时限，待审版本只在归档可读，启用后旧游标失效。切换只发出一次 Chroma 元数据写入，重试同一操作没有追加写入，两个操作都未重新计算嵌入。另一账号读取归档原文或执行版本替换时收到 `404`。浏览器复测覆盖了桌面和 320 像素布局、归档预览、切换后保留所选检索范围、多个在用版本时显式选择，以及缺少上传回执时重试。

在同一份 Chroma 索引上暂停模拟嵌入响应。v2.5.0 的另一账号执行归档和删除均返回 `429`，v2.6.0 两个操作在嵌入释放前均返回 `204`。集合已建立时，新文档上传的前置查询从 3 次降至 2 次。

v2.7.0 直接读取 v2.6.0 的已有索引。在真实 Chroma 与模拟 OAuth 环境中，打开私有文档后从另一会话归档或恢复，再翻页仍能打开同一文档。归档内的目录与查找接口对其他账号返回 `404`。桌面和 320 像素浏览器复测了小节查找、正文高亮和同页定位。三页 PDF 的第二页为空，目录保留原第 1、3 页。

用同一份 84 片段的虚构巡检标准实测，完整正文接口的 UTF-8 响应体为 127,007 字节，目录接口的 12 项位置为 578 字节。打开阅读器时按需读取正文，目录在展开工具时加载，同页定位复用已显示的片段。

v2.8.0 在真实 Chroma 上复用了 v2.7.0 的私有测试索引。模拟嵌入服务离线时，单独查找仅出现在小节标题或文件名中的编号，仍能读取正文。五次直接编号查询共扫描一次标题元数据，嵌入请求为零。归档、恢复、版本切换及回滚后，结果随索引版本更新，其他账号和未选中的文档均被排除。

模拟生成互换 P1 与 P2 的确认时限，或给出多项时限却省略编号时，应用提供带引用的原文。正确的逐项时限仍正常展示，P1 的「每 30 分钟同步」与 P2 的「30 分钟内确认」可同时存在。标题中的故障编号也可以作为回答依据。

v2.9.0 用同一份带删除修订的 Word 文件进行真实 Chroma 复测。旧版收录了撤销的 90 分钟及 45 分钟，新版保留当前的 10 分钟时限。模拟第一次嵌入失败后，浏览器可继续原来的归档重试。复测覆盖同一新版收录回执的复用、替换、回滚、账号隔离和 320 像素界面。

服务在启动 SSE 异步处理前写入安全响应头。每轮 8 个并发请求、共 1,040 个请求的本地复测中，修复前有 7 个响应头无法解析，修复后全部收到合法的 HTTP 响应。 [Spring Security HeaderWriterFilter](https://docs.spring.io/spring-security/site/docs/current/api/org/springframework/security/web/header/HeaderWriterFilter.html)

v2.10.0 将备份归档的校验放到服务重启后。对照演练中，v2.9.0 校验时 Chroma 仍处于停止状态。新版注入校验失败时，应用与 Chroma 均已启动，失败归档未发布。恢复脚本在独立数据卷中启动 Chroma 验证集合目录，集成检查随后读取归档原文并检索在用向量。

v2.11.0 使用真实 Chroma 与模拟模型复测复盘时限和百分比。把「两个工作日」改为「三个工作日」时，应用展示带引用的原文。等值的中文和阿拉伯数字可以通过核对。Java 回归用例同时覆盖把一次性时限改成周期任务和改动次数上限。

v2.12.0 在真实 Chroma 上使用模拟模型验证发布窗口。若模型将冻结日写入常规发布窗口，界面展示原文。真实 Chroma 和模拟 OAuth 的迁移演练从原 v2.11.0 索引开始，覆盖 Markdown 归档重试、审阅、切换、回滚及账号隔离。浏览器故障注入检查验证读取重试恢复标题和正文高亮。

v2.13.0 使用实际 Chroma 和模拟 OAuth、Ollama 验证了归档与并发问答。两份已选文档中有一份被另一会话归档时，精确查找翻页、缓存命中的问答，以及正在等待嵌入的请求都会提示重新选择。还核对了跨账号访问、恢复后的查找、正文中原有 `[1]` 的显示及导出。

用同一份合成的 180 段文档和同一个查找词对比 v2.12.0 与 v2.13.0。每版执行 8 次文内查找，结果一致，全文读取次数从 8 次降至 1 次。后 7 次查找的 Chroma 响应正文合计从 2,020,921 字节降至 2,828 字节。预热后把文档移出原范围，再查仍返回 `404`。

v2.14.0 用真实 Chroma 复现了另一个会话在两次列表读取之间归档文件的情况。统一读取后的并发复测中，同一文件只出现一次。每版在同一份测试文档库执行 16 次完整刷新，返回的文档一致，Chroma 读取次数从 32 降至 16。模拟 OAuth 的 Word 迁移演练覆盖原文件重传去重、归档重新提取、审阅、版本替换、回滚及跨账号隔离。模拟生成把「1 至 5 次」改成「2 至 5 次」时返回原文，等值的中文写法通过校验。

v2.15.0 在 30 份文档、共 4,690 段的同一测试索引上，从冷缓存开始重复 5 次单文档小节编号查找。两版结果一致，读取均为 1 次。元数据从全空间的 4,690 段、约 1.57 MB 缩小到所选文档的 180 段、约 60.8 KB。浏览器复测了全角高亮、引用定位，以及模型繁忙、HTTP 503 和流提前结束后的重试恢复。模拟生成把「超过 2%」改为「为 2% 时」，应用显示带引用的原文。

v2.16.0 在真实 Chroma 与模拟 Ollama 上对比 12 个并发 `/healthz` 请求。两版的响应一致，Chroma 和 Ollama 各自收到的探测请求从 12 次降到 1 次。浏览器模拟了健康状态变差、后台停查和恢复到前台后的重新检查，并实测模型不可用时「仅搜原文」仍可定位和导出原词命中。模拟回答把「工作日 17:30」改成「每天 17:30」时，系统展示带引用的原文。

v2.17.0 在 1440 像素和 320 像素宽的浏览器中延迟片段读取，连续点击两个查找结果，确认阅读器定位到最后点击的位置并保留命中高亮。若最后点击的片段已经显示，阅读器直接定位。同一份 Word 样本经旧版导入后为一个普通片段，按新版规则重新提取后得到三个可定位的小节。真实 Chroma 与模拟 OAuth 验证了重复上传、归档审阅、账号隔离、版本替换和回滚。

v2.18.0 在真实 Chroma 上验证了跨换行匹配和原文高亮，以及文内查找时的归档读取、账号隔离、删除和重新导入。模拟生成正确引用了小节标题中的 10 分钟时限，把时限改为 30 分钟时则返回带引用的原文。1440 和 320 像素浏览器验证了列表刷新后的阅读位置、高亮和归档状态，当前文档被删除时关闭阅读器。

v2.19.0 用真实 Chroma 和模拟 Ollama 检查了容量与速率。生成把 6 MiB 改为 6 GB 时，应用展示带引用的原文；6,144 KiB 可通过核对。检索分数不足时能定位并导出原词命中。所选文档在向量查询期间被另一会话归档时，接口以 `documentScopeChanged` 结束。另用实际上传接口验证了 6,291,456 字节的大小边界。

v2.20.0 在真实 Chroma 中对同一份 Word 文件进行了归档重新提取，核对了当前 10 分钟规则的检索、隐藏的 90 分钟旧稿的过滤，以及版本切换、回滚与跨账号隔离。1440 和 320 像素浏览器验证了同标签页定位、归档链接、浏览器前进后退，以及上传完成后继续尚未处理的跨空间链接。

| 接口 | 用途 |
| --- | --- |
| `GET /readyz` | 应用已接收请求且 Chroma 可达时返回 200。Docker 和网关用它判断索引服务是否就绪 |
| `GET /healthz` | 分别报告 `indexReady`、`modelsReady` 和 `demoReady`。三项均为真时返回 200，关闭演示时 `demoReady` 为真。依赖探测结果最长共享 2 秒 |
| `GET /api/session` | 获取空间、登录状态和 CSRF 信息 |
| `GET /api/workspaces/{demo\|private}/documents` | 列出当前空间的文档，客户端可用响应的 `ETag` 发送 `If-None-Match` |
| `GET /api/workspaces/private/library` | 返回当前账号同次读取的 `active`、`archived` 两份列表和合计额度 `limit`，支持 `ETag` 和 `If-None-Match` |
| `GET /api/workspaces/{demo\|private}/documents/{id}/content` | 传入 `?part=55` 读取该片段所在页，省略 `part` 返回完整索引段落 |
| `GET /api/workspaces/{demo\|private}/documents/{id}/outline` | 列出当前文档的小节或 PDF 页码，每项返回第一个片段 |
| `POST /api/workspaces/{demo\|private}/documents/{id}/find` | 用 JSON 的 `phrase` 查找当前文档中匹配的小节或片段 |
| `POST /api/workspaces/private/documents` | 上传文档，multipart 字段为 `file`。同一空间重传同名同内容文件时返回已收录记录 |
| `GET /api/workspaces/private/documents/archived` | 列出当前账号的归档文档 |
| `POST /api/workspaces/private/documents/archived` | 上传至归档，multipart 字段为 `file`。Word 和 Markdown 可附带 `?reextract=true`，按当前提取规则收录原件供审阅 |
| `GET /api/workspaces/private/documents/archived/{id}/content` | 读取已归档文档，可用 `part` 定位片段 |
| `GET /api/workspaces/private/documents/archived/{id}/outline` | 读取当前账号归档文档的目录 |
| `POST /api/workspaces/private/documents/archived/{id}/find` | 在当前账号的指定归档文档内查找 |
| `PUT /api/workspaces/private/documents/{id}/archive` | 将当前账号的文档移入归档 |
| `DELETE /api/workspaces/private/documents/{id}/archive` | 恢复归档文档的检索资格 |
| `PUT /api/workspaces/private/documents/{id}/replacement/{archivedId}` | 启用同名的归档文档并归档在用版本。成功返回 `204` |
| `DELETE /api/workspaces/private/documents/{id}` | 永久删除当前账号的文档索引 |
| `POST /api/workspaces/{demo\|private}/ask` | 接收问题、文档范围与查询方式，返回 SSE |

`question` 接收 1–500 个字符，`documentIds` 接收最多 30 个文档 ID。省略范围或传空数组会检索全部文档。已有调用可继续传单个 `documentId`。显式范围中的任一文档已归档、删除或当前空间不可访问时，SSE 以 `failure.status=409`、`failure.code=documentScopeChanged` 结束，此轮没有 `sources`。刷新文档列表并由用户确认新范围后，再提交请求。`mode` 默认是 `answer`，`search` 对应仅搜原文，`exact` 对应精确查找。全角或半角编号命中正文时，`sources[].match` 以原文为准，采用 UTF-16 起止位置，起点包含，终点排除。

文内查找的 `phrase` 接收 1–500 个字符。结果按片段号排序，`sectionMatch` 与 `textMatch` 分别表示标题和正文首处命中的 UTF-16 起止位置。标题相同的连续片段只报告一次标题命中，正文匹配按片段返回。

精确查找与文内查找的输入包含空白时，每组连续空白可以匹配同一片段中的一组 Unicode 空白。偏移仍对应原文，包括原有换行和缩进。 [Java Pattern](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/regex/Pattern.html) · [Rust regex](https://docs.rs/regex/latest/regex/#perl-character-classes-unicode-friendly)

问答可传入 `previousQuestions` 接续前文，按时间顺序传最多两条问题，每条 1–500 个字符。`streamDraft` 控制是否返回生成草稿，浏览器默认传 `false`。API 省略该字段时会返回流式增量，兼容已有调用。

```json
{
  "question": "它多久同步一次进展？",
  "previousQuestions": ["P1 故障需要在多久内确认？"],
  "streamDraft": false
}
```

精确查找通过 `done.nextCursor` 和 `done.previousCursor` 提供相邻页的游标。请求相邻页时沿用原问题和文档范围，将相应值传入 `cursor`。索引或范围变化时，SSE `failure.status` 为 `409`。确认范围后重新查找时省略 `cursor`，从当前索引的第一页开始。浏览器的导出按钮保存当前显示的精确查找结果。

SSE 事件包括 `status`、`sources`、`token`、`replace`、`done` 与 `failure`。`token` 携带可选的草稿增量，`replace` 携带本轮最终展示的带引用回答、原文摘录或拒答。原文检索成功时发送 `sources` 与 `done`，其中 `done.outcome` 为 `matched`，`cited` 为空数组。仅搜原文直接命中正文中的完整编号时，`sources[].match` 也包含首处命中的 UTF-16 偏移。写操作和 SSE 请求使用会话 Cookie 与 CSRF 请求头。

带引用的 `replace` 另有 `citationSpans` 数组。每项的 `number` 对应 `done.cited` 中的编号，`start` 与 `end` 标出服务端在 `replace.text` 添加的 `[n]`，采用 UTF-16 偏移，起点包含，终点排除。

`done.missingCodes` 列出本轮未找到依据的编号。`search` 仍会返回已命中的原文。私有接口可以带 `X-KB-Account`，值为 `/api/session` 返回的 `accountId`。浏览器用它核对当前会话是否属于页面预期的账号。会话账号不同则返回 `403`。

已有依据的请求因模型繁忙或生成失败而返回原文摘录时，`done.outcome` 为 `excerpt`，同时附带 `done.fallback`。`modelBusy` 表示推理槽繁忙，`generationUnavailable` 表示生成接口失败或超时。引用编号来自该轮先前发送的 `sources`。

`done.fallback` 为 `quantityMismatch` 或 `citationMismatch` 时，分别表示生成内容的数值条件或文档编号与引用冲突。此时 `done.outcome` 为 `excerpt`，`replace` 事件提供原文摘录。

`search` 模式按原词命中时，`done.outcome` 为 `matched`。`done.fallback` 可为 `semanticMissLiteral`、`embeddingBusyLiteral` 或 `embeddingUnavailableLiteral`，分别代表语义检索未命中、嵌入繁忙或不可用。`sources[].match` 给出原词在原文中的 UTF-16 偏移，`done.cited` 为空数组。

`done.fallback` 为 `embeddingBusy` 或 `embeddingUnavailable` 时，表示语义检索降级为按完整编号查正文。根据命中和模式，`done.outcome` 可为 `excerpt`、`matched` 或 `insufficient`。

## 云端部署

仓库提供单机 Docker Compose、Caddy HTTPS、OAuth2 回调、低内存配置和 Chroma 备份恢复演练。当前提供本地演示，待云主机开通后再发布公网地址。 [腾讯云 / 阿里云部署步骤](docs/deployment.md)
