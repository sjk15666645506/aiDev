# AIDev

AI 学习项目。Java 后端 REST API + Agent 引擎 + Vue 3 前端。

## 功能

- **💬 聊天** — 直接对话配置的 DeepSeek 模型
- **📚 知识库 RAG** — 文档摄入 → 向量+全文混合检索（RRF）→ 多轮改写 / LLM 精排 → 引用溯源 + 忠实度校验
- **🧪 RAG 评测** — eval_set 评测集 + 自动化评测脚本（Hit@k / MRR / 关键词覆盖率 / 忠实度分布）
- **🤖 Agent** — ReAct 循环 + Tool Calling + 双重确认

## 快速开始

### 1. 后端

```bash
export DEEPSEEK_API_KEY=sk-xxxxx

# 启动依赖服务
brew services start meilisearch
docker build -t aidev-redis -f Dockerfile.redis .
docker run -d --name aidev-redis -p 6379:6379 --restart unless-stopped aidev-redis
docker run -d --name qdrant -p 16333:6333 -p 16334:6334 \
  -v qdrant_data:/qdrant/storage --restart unless-stopped qdrant/qdrant
ollama pull bge-m3
ollama pull qwen3-vl:8b

# 启动 Spring Boot
mvn spring-boot:run
```

### 2. 文档入库

```bash
# 方式一：Python 目录同步，解析/索引通过后端统一发布
pip install -r ingestion-pipeline/requirements.txt
python3 ingestion-pipeline/ingest.py <文档目录> --base-url http://localhost:8081
# --watch 监听目录；--recreate 重新处理当前目录，不清空知识库；--dry-run 只预览

# 方式二：文件上传，返回 HTTP 202 + taskId
curl -X POST http://localhost:8081/api/knowledge/ingest/upload -F 'file=@/绝对路径/文档.md'
# 显式替换时增加 -F 'docId=<目标文档ID>'
curl http://localhost:8081/api/knowledge/ingest/tasks/<taskId>
# 仅在需要修复全文索引时手动重建，默认上传已经维护双索引
curl -X POST http://localhost:8081/api/knowledge/sync/meilisearch
```

### 3. 前端

```bash
cd /path/to/aiDev-vue
npm install
npm run dev
# 访问 http://localhost:5173
```

## 知识库问答接口

`POST /api/chat/knowledge` 请求：

```json
{
  "question": "xxx",
  "limit": 5,
  "history": [
    {"role": "user", "content": "..."},
    {"role": "assistant", "content": "..."}
  ]
}
```

响应：

```json
{
  "reply": "回答内容",
  "sources": [
    {"index": 1, "file_name": "xxx.md", "file_path": "...", "chunk_index": 0, "score": 0.016}
  ],
  "verification": {"faithfulness": "HIGH", "reason": "..."}
}
```

- `history` 可选：有历史时先经 LLM 改写为独立检索问题（多轮指代消解）
- `sources`：引用来源，`index` 与回答中的 `[编号]` 对应
- `verification`：非流式与流式均支持忠实度校验（HIGH / MEDIUM / LOW，附理由），status 为 VERIFIED；关闭或失败时明确返回 UNVERIFIED，不代表回答可信
- `retrieval`：status 为 OK / DEGRADED / EMPTY / UNAVAILABLE，warnings 告知降级原因。向量失败仍尝试全文检索；无足够参考内容时明确拒答
- `sources.text` 保存实际送入模型的参考文本快照，前端可展开查看；location 是命中位置，context_range 是扩展请求的分片窗口
- `POST /api/chat/knowledge/stream` 使用 NDJSON：sources → retrieval → reply（模型增量）→ verification → done。中途异常返回 error，前端保留部分回答而不宣称完成

`application.yml` 中的 RAG 可调项：

```yaml
rag:
  score-threshold: 0.01      # RRF 分数最低阈值
  chunk:
    max-chars: 2200          # 单块最大字符数（章节/页边界不跨段合并）
    overlap-chars: 300       # 块间重叠字符数
  rewrite:
    enabled: true            # 多轮指代消解改写
  rerank:
    enabled: true            # LLM 精排
    top-n: 10
    candidate-chars: 1500    # 精排提示词单候选最大字符数
  verify:
    enabled: true            # 非流式忠实度校验
```

## RAG 评测

```bash
# 需先启动后端并完成文档入库
python3 scripts/rag_eval/rag_eval.py --base-url http://localhost:8081
# 可选：--eval-set 指定评测集路径，--out 将报告写入文件
```

- 评测集 `scripts/rag_eval/eval_set.jsonl`，每行一个用例：`id` / `question` / `history`（可选）/ `expected_files` / `expected_keywords`
- 指标：Hit@k、MRR、关键词覆盖率、引用编号有效率、规则拒答率、失败率、校验覆盖率、忠实度分布、P50/P95 耗时；失败请求按零分计入适用指标
- 36 条样本，含 5 条多轮与 4 条拒答。先将 README.md 与 AIDev-architecture.md 摄入隔离知识库，再执行评测；样本不是业务质量保证
- `--json-out /tmp/baseline.json` 保存基线，改造后使用 `--baseline /tmp/baseline.json --out /tmp/rag_eval_report.md` 输出同语料、同模型配置对比
- `--validate-only` 仅校验评测集，不调用模型。真实评测需要可用的模型密钥，未执行时不能宣称效果改善
- **评测噪声提示**：36 条小样本 + LLM（改写/精排/校验）非确定性，同一索引多次运行 hit@k / MRR 可相差 0.1~0.2（实测同一 240 分片索引 hit@k 在 0.41~0.63 间波动）；单轮对比不足以判定配置优劣，需扩充评测集（100+ 条）或同配置多轮取均值

## 文档生命周期

同名不同内容默认共存；同名、同来源、同内容重复上传复用已有结果。只有传入目标 `docId` 才替换指定文档。删除也按 docId，不按展示文件名。

上传返回任务，分块与向量化在单 worker、有界队列中执行。新批次双索引确认成功后才发布，入库失败保留原版本；旧分片及失败批次的清理失败会自动重试。删除响应的 cleanupPending 表示已从检索移除但物理清理未完成。

任务与发布记录存于 `.aidev-knowledge`（可用 `knowledge.storage-dir` 改目录）。该目录必须持久化，不能删除或与另一个实例共享。此方案仅支持单实例；不是跨 Qdrant/Meili 的强事务。

Python 目录同步在当前目录保存 `.aidev-ingestion-*.json` 清单，只删除自己登记且已从该目录消失的文档，不删除其他目录或浏览器上传的文档。Office/PDF/EPUB 走后端解析，代码文本和图片描述通过 `/ingest/text` 提交。

旧 CLI 的 Qdrant、Meili、embedding 和多集合参数不再支持，统一使用 `--base-url` 连接后端；索引和模型由后端配置管理。`--list` 查询后端知识库列表，`--recreate` 不再删除集合。

前端历史对话仍以 JSON 文件保存在用户选择的本地目录，清浏览器缓存可能丢失授权句柄，但不会删除磁盘文件；重新选择目录可恢复。暂不引入鉴权或服务端会话存储。

## 项目结构

```
├── src/main/java/com/deepseek/demo/    ← Java 后端主代码
├── ingestion-pipeline/                  ← 文档摄入工具（ingest.py）
├── scripts/rag_eval/                    ← RAG 评测集与评测脚本
（Vue 前端位于独立的 aiDev-vue 仓库）
└── pom.xml
```

## 脚本说明

| 脚本 | 用途 | 运行 |
|------|------|------|
| `ingestion-pipeline/ingest.py` | 目录同步与监听，写入/删除统一经后端任务流程 | `python3 ingestion-pipeline/ingest.py <文档目录> --base-url http://localhost:8081` |
| `scripts/rag_eval/rag_eval.py` | RAG 评测：逐条调用 `/api/chat/knowledge`，输出 Hit@k / MRR / 关键词覆盖率 / 忠实度分布 | `python3 scripts/rag_eval/rag_eval.py --base-url http://localhost:8081` |
| `scripts/pywc.py` | wc 风格的行/词/字符统计 CLI（练习脚本），支持 `--json`、`--chars` | `python3 scripts/pywc.py <文件>` |
| `scripts/test_pywc.py` | `pywc.py` 的 pytest 单元测试 | `pytest scripts/test_pywc.py` |

## 依赖服务

| 服务 | 用途 | 默认地址 |
|------|------|---------|
| DeepSeek API | LLM 问答 | https://api.deepseek.com |
| Qdrant | 向量数据库（HTTP 16333 / gRPC 16334） | localhost:16333 |
| Ollama | 本地 embedding 模型 | localhost:11434 |
| Meilisearch | 全文检索引擎 | localhost:7700 |
| Redis | 会话/确认点存储 | localhost:6379 |

## API Key 配置

`application.yml` 中 `deepseek.api-key` 使用 `${DEEPSEEK_API_KEY}` 占位符，通过环境变量传入：

```bash
export DEEPSEEK_API_KEY=sk-xxxxx
```
