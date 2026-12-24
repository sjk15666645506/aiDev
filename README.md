# AIDev

AI 学习项目。Java 后端 REST API + Agent 引擎 + Vue 3 前端。

## 功能

- **💬 聊天** — 直接对话 DeepSeek V4 Flash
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
ollama pull nomic-embed-text

# 启动 Spring Boot
mvn spring-boot:run
```

### 2. 文档入库

```bash
# 方式一：Python 管线（同时写入 Qdrant 与 Meilisearch）
pip install -r ingestion-pipeline/requirements.txt
python3 ingestion-pipeline/ingest.py <文档目录> --recreate --meili-url http://localhost:7700

# 方式二：Java 接口（写入 Qdrant，支持 docx/pdf/pptx/xlsx 等；再全量同步到 Meilisearch）
curl -X POST http://localhost:8081/api/knowledge/ingest/doc \
  -H 'Content-Type: application/json' -d '{"path":"/绝对路径/文档.md"}'
curl -X POST http://localhost:8081/api/knowledge/sync/meilisearch \
  -H 'Content-Type: application/json' -d '{}'
```

### 3. 前端

```bash
cd aiDev-vue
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
- `verification`：非流式忠实度校验（HIGH / MEDIUM / LOW，附理由）；关闭或校验失败时不返回该字段
- `POST /api/chat/knowledge/stream` 流式输出：首行 `{"sources":[...]}`，随后逐字符 `{"reply":"x"}`，末行 `{"done":true}`

`application.yml` 中的 RAG 可调项：

```yaml
rag:
  score-threshold: 0.01      # RRF 分数最低阈值
  rewrite:
    enabled: true            # 多轮指代消解改写
  rerank:
    enabled: true            # LLM 精排
    top-n: 10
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
- 指标：Hit@k、MRR、关键词覆盖率、忠实度分布

## 项目结构

```
├── src/main/java/com/deepseek/demo/    ← Java 后端主代码
├── ingestion-pipeline/                  ← 文档摄入工具（ingest.py）
├── scripts/rag_eval/                    ← RAG 评测集与评测脚本
├── aiDev-vue/                           ← Vue 3 前端
└── pom.xml
```

## 脚本说明

| 脚本 | 用途 | 运行 |
|------|------|------|
| `ingestion-pipeline/ingest.py` | 多格式文档摄入：抽取 → 分块 → Ollama 向量化 → 写入 Qdrant/Meilisearch，支持增量更新与目录监听 | `python3 ingestion-pipeline/ingest.py <文档目录> --recreate --meili-url http://localhost:7700` |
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
