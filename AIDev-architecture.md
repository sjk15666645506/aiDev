# AIDev 项目架构文档

> RAG 系统 + Agent 引擎。
> Java 后端提供 REST API + Agent 引擎，Python 脚本负责文档摄入。
> LLM 统一使用 **DeepSeek V4 Flash**（云端 API），无本地模型。
> 基于 macOS (M5) 开发与运行。

---

## 术语表

| # | 术语 | 中文 / 说明 |
|---|------|-------------|
| ① | **RAG** | Retrieval-Augmented Generation，检索增强生成。先检索相关知识，再让 LLM 基于检索结果回答问题，减少幻觉 |
| ② | **LLM** | Large Language Model，大语言模型（DeepSeek V4 Flash）。理解并生成自然语言 |
| ③ | **Embedding** | 向量化。将文本映射为高维空间中的数值向量，语义相近的文本向量距离更近 |
| ④ | **Vector** | 向量。Embedding 输出的数值数组，本系统使用 1024 维向量 |
| ⑤ | **Qdrant** | 向量数据库。专门存储和检索向量数据的服务，支持余弦相似度搜索 |
| ⑥ | **Collection** | Qdrant 中的集合，类似关系数据库中的表，一组向量的容器 |
| ⑦ | **Cosine 距离** | 余弦相似度。衡量两个向量方向的接近程度，值越接近 1 表示语义越相似 |
| ⑧ | **Meilisearch** | 轻量级全文搜索引擎，使用 BM25 算法进行关键词匹配搜索 |
| ⑨ | **BM25** | 全文检索排序算法。根据关键词在文档中出现的频率和稀有度计算相关性得分 |
| ⑩ | **RRF** | Reciprocal Rank Fusion，倒数排序融合。合并多路检索结果的排序算法，公式 `1/(k+rank)` |
| ⑪ | **Chunk** | 分片/块。将长文档切分成多个小片段分别索引，便于精确检索 |
| ⑫ | **Ollama** | 本地运行 Embedding / 视觉模型的工具（bge-m3、qwen3-vl） |
| ⑬ | **bge-m3** | Ollama 上的开源多语言 Embedding 模型，输出 1024 维向量 |
| ⑭ | **Token** | 词元。LLM 处理文本的最小单位，中文约 1 字 ≈ 1-2 tokens，英文约 1 词 ≈ 1-2 tokens |
| ⑮ | **Context Window** | 上下文窗口。LLM 能接收的最大 token 数，DeepSeek 为 1M（约 100 万 tokens） |
| ⑯ | **SSE** | Server-Sent Events，服务端推送事件。HTTP 长连接方式逐字符/逐块推送数据 |
| ⑰ | **RestTemplate** | Spring 提供的 HTTP 请求客户端，用于调用外部 REST API |
| ⑱ | **MD5** | 哈希算法。将任意数据映射为固定长度指纹，用于判断文件是否变更 |
| ⑲ | **watchdog** | Python 文件系统监听库，实时监控目录中的文件创建/修改/删除 |
| ⑳ | **防抖 (debounce)** | 连续触发时只执行最后一次，本系统设为 2 秒，避免频繁保存导致重复索引 |
| ㉑ | **Redis** | 内存键值数据库。本系统用于存储会话状态和确认点，String 类型 + JSON，TTL 自动过期 |
| ㉒ | **Agent** | 智能体。本系统的 ReAct 引擎，LLM 自主规划操作、调用工具、迭代执行直至完成任务 |
| ㉓ | **ReAct** | Reasoning + Acting 循环。LLM 交替进行推理决策和工具调用，每一步基于上一步结果继续 |
| ㉔ | **Tool Calling** | LLM 调用预定义 API 的机制。DeepSeek 原生支持 function calling，返回 tool_calls |
| ㉕ | **Confirmation** | 确认机制。操作计划确认 + 写操作二次确认，HITL（Human-in-the-Loop）保障安全 |

---

## 一、系统总览

```
┌──────────────────────────────────────────────────────────────────────┐
│                          用户 / 客户端                                 │
│                    (HTTP / cURL / Vue 前端)                          │
└────────────────────┬───────────────────────────────────────────────┘
                     │
                     ▼
┌────────────────────────────────────────────────────────────────────────┐
│                  Java Spring Boot Backend (port 8081)                  │
│                                                                        │
│  ┌──────────────┐  ┌──────────────┐  ┌────────────┐ │
│  │ DeepSeekCtrl  │  │KnowledgeCtrl │  │ AgentCtrl  │ │
│  │ /api/chat/**  │  │/api/knowledge│  │ /api/agent │ │
│  └───┬───┬───────┘  └──────┬───────┘  └──────┬─────┘ │
│      │   │                 │                  │       │
│      ▼   ▼                 ▼                  ▼       │
│  ┌─────────────┐  ┌──────────────────┐                 │
│  │ LangChain4j │  │  AgentSvc ㉒      │                 │
│  │ LlmSvc      │  │  (ReAct 循环㉓)    │                 │
│  │ (DS V4)     │  └────────┬─────────┘                 │
│  └─────────────┘           │                          │
│                            │                           │
│  ┌────────────────────────────────────┐                 │
│  │          Agent 模块组件             │                 │
│  │  ┌──────────────┐  ┌────────────┐  │                 │
│  │  │ ToolRegistry │  │Conversation│  │                 │
│  │  │ (@Tool扫描)   │  │Store(Redis)│  │                 │
│  │  └──────────────┘  └────────────┘  │                 │
│  │  ┌──────────────┐  ┌────────────┐  │                 │
│  │  │ Confirmation │  │  Tools     │  │                 │
│  │  │ Store(Redis) │  │(Task)      │  │                 │
│  │  └──────────────┘  └────────────┘  │                 │
│  └────────────────────────────────────┘                  │
│                                                          │
│  ┌─────────────┐  ┌──────────────────┐                   │
│  │GeneralRagSvc①│  │  (RAG编排)        │                   │
│  └────────┬─────┘  └──────────────────┘                               │
│           │                                                           │
│  ┌────────┼────────┐                                                  │
│  ▼        ▼        ▼                                                  │
│  ┌──────────────┐  ┌──────────────┐  ┌──────────────┐                │
│  │ VectorService│  │MeiliSearchSvc│  │  FileParser   │                │
│  │ (Qdrant⑤向量) │  │(BM25⑨全文)   │  │(PDFBox/POI)   │                │
│  └──────┬───────┘  └──────┬───────┘  └──────────────┘                │
└─────────┼──────────────────┼──────────────────────────────────────────┘
          │                  │
          ▼                  ▼
┌─────────────────┐  ┌──────────────────────┐  ┌─────────────────┐
│  Qdrant (16333) │  │ Meilisearch (7700) ⑧│  │  Redis (6379) ㉑│
│  向量数据库⑤     │  │  全文搜索引擎          │  │  会话/确认点存储  │
│  collection⑥:   │  │ index: aiknowledge-doc│  │  TTL 自动过期   │
│  aiknowledge-doc│  └──────────────────────┘  └─────────────────┘
└────────┬────────┘
          │
          ▼
┌────────────────────────────────────┐
│  Ollama (11434) ⑫                  │
│  └── bge-m3⑬ (embedding)          │
└────────────────────────────────────┘

┌────────────────────────────────────┐
│  Ingestion Pipeline                │
│                                   │
│  ingestion-pipeline/                 │
│  └── ingest.py  提交入库任务 → 后端  │
└────────────────────────────────────┘
```

---

## 二、项目结构

```
AIDev/                                    # Java + Python 混合项目（macOS）
├── pom.xml                                # Maven 配置 (Spring Boot 3.5.16, Java 21)
├── .gitignore                             # 忽略 .venv/ __pycache__/ .idea/ 等
├── AIDev-architecture.md                  # 本架构文档
├── README.md                              # 项目说明
├── src/main/java/com/deepseek/demo/
│   ├── DeepSeekApplication.java           # Spring Boot 入口
│   ├── config/
│   │   ├── AppConfig.java                 # RestTemplate⑰ 连接池(32总/8路由) + 超时(5s/30s)
│   │   └── RedisConfig.java               # Redis㉑ 配置 Bean
│   ├── annotation/                        # Agent㉒ 注解层
│   │   ├── Tool.java                      # @Tool 注解
│   │   ├── ToolDomain.java                # @ToolDomain 领域枚举
│   │   ├── ToolParam.java                 # @ToolParam 注解
│   │   └── ActionType.java                # 枚举 READ / WRITE㉕
│   ├── controller/
│   │   ├── DeepSeekController.java        # 聊天 & 知识库 API（含 history / sources / verification）
│   │   ├── KnowledgeController.java       # 入库任务受理/查询、文档列表/删除、索引重建 API
│   │   ├── AgentController.java           # Agent㉒ 对话 & 确认 API
│   │   └── GlobalExceptionHandler.java    # 全局异常处理（@RestControllerAdvice）
│   ├── dto/
│   │   ├── AgentResponse.java             # Agent 统一响应
│   │   └── ConfirmationPoint.java         # 确认点㉕ DTO
│   ├── filter/
│   │   └── TraceFilter.java               # 全链路 traceId 注入（MDC + X-Trace-Id 响应头）
│   ├── service/
│   │   ├── ILlmService.java               # LLM 调用接口（LangChain4j 原生类型）
│   │   ├── LangChain4jLlmService.java      # 唯一 LLM 实现（OpenAiChatModel 适配 DeepSeek API）
│   │   ├── IVectorSearchService.java       # 向量检索接口（VectorService 实现）
│   │   ├── IToolRegistry.java              # 工具注册接口（ToolRegistry 实现）
│   │   ├── GeneralRagService.java         # 文档 RAG① 编排（改写→检索→精排→生成→忠实度校验）
│   │   ├── QueryRewriteService.java       # 多轮指代消解：LLM 改写检索问题
│   │   ├── RerankService.java             # LLM 精排（listwise 打分）
│   │   ├── FaithfulnessService.java       # 回答忠实度校验（LLM-as-judge）
│   │   ├── VectorService.java             # 混合检索(RRF⑩ + 中文 bigram 关键词) + 上下文扩展
│   │   ├── QdrantClient.java              # Qdrant⑤ HTTP 通信（含按 file_path 删除分片）
│   │   ├── EmbeddingClient.java           # Embedding③ + 缓存
│   │   ├── MeiliSearchService.java        # Meilisearch⑧ 全文搜索
│   │   ├── FileParser.java                # docx/pdf/pptx/xlsx 文件解析（POI + PDFBox）
│   │   ├── AgentService.java              # Agent㉒ 编排 + 确认回调
│   │   ├── ReActEngine.java               # ReAct㉓ 循环核心 + autoMatchTool + 确认点创建
│   │   ├── LlmContext.java                # ThreadLocal 传递 LLM 请求上下文
│   │   ├── AgentFallback.java             # 兜底回复生成
│   │   ├── DomainRouter.java              # Layer1: 意图→领域分类
│   │   ├── ToolRegistry.java              # 工具注册中心（注解扫描/反射执行）
│   │   ├── ToolMeta.java                  # 工具元数据模型
│   │   ├── ToolRetriever.java             # Layer2: 语义+频率工具召回
│   │   ├── ToolVectorStore.java           # 工具 Embedding 内存向量存储
│   │   ├── CapabilityGuard.java           # Layer3: 执行前能力关键词校验
│   │   ├── CapabilityKeywords.java        # 域→关键词映射（11 组中英文）
│   │   ├── FrequencyTracker.java          # 工具调用频率追踪（时间衰减）
│   │   ├── SubAgent.java                  # 子 Agent 执行器（多 Agent 协作）
│   │   └── tools/
│   │       ├── TaskTools.java             # 任务管理工具集
│   │       ├── ExternalTools.java         # 外部服务工具集
│   │       └── MultiAgentTools.java       # 多 Agent 委派工具集
│   ├── store/                             # 持久化层（Redis + 本地缓存降级）
│   │   ├── IConversationStore.java        # 会话存储接口
│   │   ├── ConversationStore.java         # 会话上下文存储（Redis, TTL 30min）
│   │   ├── ConfirmationStore.java         # 确认点存储（Redis, TTL 5min）
│   │   └── LocalCache.java                # 本地缓存（TTL + 容量上限逐出）
│   └── util/
│       ├── ChatMessageJsonUtil.java        # ChatMessage ↔ JSON 序列化
│       └── StringUtils.java               # 公共字符串工具
├── src/main/resources/
│   ├── application.yml                    # 本地配置（${DEEPSEEK_API_KEY}）
│   └── application.yml.example            # 配置模板
├── src/test/java/com/deepseek/demo/
│   ├── controller/
│   │   ├── DeepSeekControllerTest.java
│   │   ├── KnowledgeControllerTest.java
│   │   └── AgentControllerTest.java
│   ├── dto/
│   │   └── AgentResponseTest.java
│   ├── service/
│   │   ├── AgentServiceTest.java
│   │   ├── CapabilityGuardTest.java
│   │   ├── DomainRouterTest.java
│   │   ├── FaithfulnessServiceTest.java
│   │   ├── FileParserTest.java
│   │   ├── GeneralRagServiceTest.java
│   │   ├── QueryRewriteServiceTest.java
│   │   ├── RerankServiceTest.java
│   │   ├── ToolRegistryTest.java
│   │   ├── ToolRetrieverTest.java
│   │   ├── ToolVectorStoreTest.java
│   │   └── VectorServiceTest.java
│   └── store/
│       ├── ConversationStoreTest.java
│       └── ConfirmationStoreTest.java
├── ingestion-pipeline/                    # Python 数据管线
│   ├── ingest.py                          # 目录同步清单 + 调用后端入库任务 API
│   └── requirements.txt                   # Python 依赖
├── scripts/                               # 工具脚本
│   ├── pywc.py                            # 简化版 wc 工具
│   ├── test_pywc.py                       # pywc 测试
│   └── rag_eval/                          # RAG 评测
│       ├── eval_set.jsonl                 # 评测集（36 条，含多轮/拒答用例）
│       └── rag_eval.py                    # 评测脚本（Hit@k/MRR/关键词覆盖/忠实度）
└── aiDev-vue/                             # Vue 3 前端应用
    ├── src/
    │   ├── api/index.ts                   # API 封装
    │   ├── pages/
    │   │   ├── ChatPage.vue               # 聊天页面
    │   │   ├── AgentPage.vue              # Agent 对话页面
    │   │   ├── KnowledgeQAPage.vue        # 知识库问答页面
    │   │   ├── KnowledgeSearchPage.vue    # 知识库搜索页面
    │   │   └── DocumentPage.vue           # 文档管理页面
    │   ├── router/index.ts                # 路由配置
    │   ├── layouts/MainLayout.vue         # 主导航布局
    │   └── App.vue                        # Vue 根组件
    ├── vite.config.ts                     # Vite 配置（代理 /api → localhost:8081）
    └── package.json
```

---

## 三、核心组件

### 3.1 组件职责矩阵

| 组件 | 职责 | 端口 | 技术栈 |
|------|------|------|--------|
| DeepSeekController | 聊天、RAG①、知识库搜索的 HTTP 入口（支持 `history` / `sources` / `verification`） | 8081 | Spring Boot |
| KnowledgeController | 入库任务与文档管理 HTTP 入口 | 8081 | Spring Boot |
| KnowledgeIngestionService | 文件解析、分块、受控异步写入、发布与残留清理 | — | Java |
| KnowledgeStore | 本地任务及已发布批次的原子登记 | — | JSON 文件 |
| AgentController | Agent㉒ 对话 & 确认回调 HTTP 入口 | 8081 | Spring Boot |
| GlobalExceptionHandler | 全局异常 → JSON（@RestControllerAdvice） | — | Spring Boot |
| TraceFilter | 全链路 traceId 注入（MDC + X-Trace-Id 响应头） | — | OncePerRequestFilter |
| LangChain4jLlmService | DeepSeek V4 Flash 调用（非流式 + 流式 + Tool Calling） | — | LangChain4j 1.17.x |
| GeneralRagService | RAG① 流程编排：改写 → 检索 → 精排 → 过滤 → 组装提示 → LLM② → 忠实度校验 | — | — |
| QueryRewriteService | 多轮指代消解：有 history 时将最新问题改写为独立检索问题 | — | DeepSeek API |
| RerankService | 对 RRF⑩ 候选做 LLM listwise 精排并取前 limit 条 | — | DeepSeek API |
| FaithfulnessService | 回答结束后忠实度校验（LLM-as-judge，HIGH/MEDIUM/LOW 或 UNVERIFIED） | — | DeepSeek API |
| VectorService | 混合检索（向量 + BM25⑨ + 中文 bigram 关键词 + RRF⑩ 合并）+ 上下文扩展 | 16333 | Qdrant + Meilisearch |
| QdrantClient | Qdrant⑤ HTTP 通信（含按 file_path 删除分片） | 16333 | Qdrant REST API |
| EmbeddingClient | Embedding③ + 5min 缓存 | 11434 | Ollama bge-m3 |
| MeiliSearchService | Meilisearch⑧ BM25⑨ 全文检索 | 7700 | Meilisearch HTTP API |
| FileParser | docx/pdf/pptx/xlsx 文件文本提取 | — | Apache POI + PDFBox |
| ingest.py | 目录同步清单、提交入库/删除任务；分块、向量化与双索引由后端统一处理 | — | Python 标准库（图片描述经 Ollama⑫） |
| AgentService | ReAct㉓ 编排 + 确认回调㉕ | — | DeepSeek API㉔ |
| ReActEngine | ReAct㉓ 循环 + autoMatchTool + 确认点创建 | — | DeepSeek API |
| ToolRegistry | @Tool 注解扫描、JSON Schema 生成、反射调用 | — | Spring Bean |
| DomainRouter | Layer1: 意图→领域分类 | — | DeepSeek API |
| ToolRetriever | Layer2: 领域内语义+频率工具召回 | — | EmbeddingClient |
| CapabilityGuard | Layer3: 执行前能力关键词校验 | — | 规则引擎 |
| ConversationStore | 会话上下文 Redis㉑ 存储（降级切 LocalCache） | 6379 | Redis + Jackson |
| ConfirmationStore | 确认点 Redis㉑ 存储（降级切 LocalCache） | 6379 | Redis + Jackson |
| LocalCache | 本地缓存：TTL 过期 + 容量上限逐出 | — | ConcurrentHashMap |

### 3.2 核心接口抽象

| 接口 | 实现类 | 核心方法数 |
|------|--------|-----------|
| `ILlmService` | `LangChain4jLlmService` | 5 |
| `IVectorSearchService` | `VectorService` | 2 + 1 静态方法 |
| `IToolRegistry` | `ToolRegistry` | 7 |
| `IConversationStore` | `ConversationStore` | 12 |

### 3.3 LangChain4jLlmService — LLM 调用（唯一 LLM 服务）

基于 LangChain4j 1.17.x `OpenAiChatModel` 适配 DeepSeek API（OpenAI 兼容）。

```
LangChain4jLlmService
├── chat(message)            → chatModel.chat(userMessage)
├── chatWithSystem(prompt, msg)  → chatModel.chat(system + user)
├── chat(messages)           → chatModel.chat(List<ChatMessage>)
├── chatWithTools(messages, tools) → RestTemplate 直调 /v1/chat/completions（保留 reasoning_content）
└── chatStream(msg, callback) → OpenAiStreamingChatModel.chat()
```

- 模型由 `deepseek.model` 指定；当前配置为 `deepseek-flash`
- 所有消费者（聊天、Agent、知识库问答）共用此单一 LLM 服务

### 3.4 RAG 增强链路

```
问题（+ history）
  └─ QueryRewriteService   有 history 时 LLM 改写为独立检索问题（rag.rewrite.enabled，失败/为空降级原问题）
       └─ VectorService      向量(Qdrant) + 关键词(bigram 加权) + BM25(Meilisearch) → RRF(k=60) → 上下文扩展
            └─ RerankService LLM listwise 对前 top-n 候选打分并取前 limit（rag.rerank.enabled，失败降级原 RRF 序）
                 └─ GeneralRagService 阈值过滤(rag.score-threshold) → 字符预算截断（保持精排序）→ 编号提示词 [n] 来源: xxx
                      └─ LLM 生成回答（引用 [n]）
                           ├─ sources              [{"index","file_name","file_path","chunk_index","score"}]（流式首行输出）
                           └─ FaithfulnessService  回答结束后追加 LLM 校验（rag.verify.enabled，失败/关闭返回 UNVERIFIED）
```

- 中文关键词按二元组切分（整句中文无法与文档字面匹配）；合并后不再按"关键词命中为 0"硬删语义结果
- 上下文截断保持传入顺序（RRF 序或精排序），不再按原始 score 重排
- 流式接口 `/api/chat/knowledge/stream` 在回答结束后输出 verification，再输出 done；校验关闭或失败明确返回 UNVERIFIED
- Java 摄入由 KnowledgeIngestionService 统一分块、向量化和双索引发布；有界后台队列返回任务 ID，新批次完成后原子登记发布记录，旧分片按旧 ID 清理
- KnowledgeStore 将任务及已发布批次保存到 `.aidev-knowledge`；检索排除未发布批次，进程中断保留原版本，残留清理自动重试；仅支持单实例本地目录
- 文档 ID 独立于文件名；同名不同内容共存，同内容重复提交复用，替换必须传目标 docId
- 向量与全文检索分别降级，响应含 retrieval（OK/DEGRADED/EMPTY/UNAVAILABLE）；无参考内容明确拒答，不静默转为纯聊天
- sources 含模型实际使用的 text 快照；前端展示校验结果，并可展开引用快照。本地会话仍保存到用户选择的磁盘目录

### 3.5 ~ 3.12 （Agent 引擎等其余组件详见原文档）

---

## 四、API 接口

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/chat/knowledge` | 文档知识库问答（非流式）；入参可选 `history`，响应含 `sources`、`verification` |
| POST | `/api/chat/knowledge/stream` | 文档知识库问答（流式 SSE⑯）；首行 `{"sources":[...]}`，随后 `{"reply":"x"}`，末行 `{"done":true}` |
| POST | `/api/chat/knowledge/search` | 纯检索（不经 LLM②） |
| POST | `/api/knowledge/ingest/upload` | multipart 文件上传，返回 202 + taskId；可选 docId 显式替换 |
| POST | `/api/knowledge/ingest/text` | Python 传入统一分段及来源元数据，返回入库任务 |
| GET | `/api/knowledge/ingest/tasks/{taskId}` | 查询任务阶段、进度、失败原因 |
| GET | `/api/knowledge/docs` | 已发布文档列表，按 docId 管理 |
| POST | `/api/knowledge/docs/delete` | docId 删除，先移除检索可见性，失败的物理清理自动重试 |
| POST | `/api/knowledge/sync/meilisearch` | Qdrant⑤ → Meilisearch⑧ 全量同步 |
| POST | `/api/agent/chat` | Agent㉒ 对话入口 |
| POST | `/api/agent/confirm` | Agent 确认回调㉕ |

---

---

## 六、配置说明

> ⚠️ **安全警告**：`application.yml` 中的 `deepseek.api-key` 使用 `${DEEPSEEK_API_KEY}` 占位符，**禁止直接写入真实 key**。

```yaml
deepseek:
  api-key: ${DEEPSEEK_API_KEY}
  base-url: https://api.deepseek.com
  model: deepseek-flash

qdrant:
  host: localhost
  port: 16333
  grpc-port: 16334
  doc-collection: aiknowledge-doc

ollama:
  host: localhost
  port: 11434
  model: bge-m3
  embed-dim: 1024

meilisearch:
  host: localhost
  port: 7700

spring:
  data:
    redis:
      host: localhost
      port: 6379
      timeout: 2000

server:
  port: 8081

rag:
  score-threshold: 0.01
  chunk:
    max-chars: 2200
    overlap-chars: 300
  rewrite:
    enabled: true
  rerank:
    enabled: true
    top-n: 10
    candidate-chars: 1500
  verify:
    enabled: true

tool:
  whitelist: ${TOOL_WHITELIST:}

store:
  conversation:
    local-cache:
      max-capacity: 1000
      ttl-minutes: 30
  confirmation:
    local-cache:
      max-capacity: 500
      ttl-minutes: 5
```

---

## 七、基础设施

| 组件 | 版本 | 启动方式 |
|------|------|----------|
| Qdrant⑤ | v1.21.0 | Docker（`qdrant/qdrant`，端口 16333→6333 / 16334→6334，数据卷 `qdrant_data`） |
| Meilisearch⑧ | 1.43.0 | Homebrew (`brew services start meilisearch`) |
| Redis㉑ | 8.4.2 | Docker 容器 `aidev-redis`（`Dockerfile.redis`：`docker build -t aidev-redis -f Dockerfile.redis .`） |
| Ollama⑫ | 0.40.25 | `brew services start ollama`（embedding + 图片描述） |
| bge-m3⑬ | 1.2GB | `ollama pull bge-m3`（1024 维） |
| qwen3-vl | 6.2GB | `ollama pull qwen3-vl:8b`（图片描述，ingest.py `--vision-model`） |
| Java | 21 | Maven 管理（`maven.compiler.release=21`） |
| Python | 3.14 | `.venv`（`pip install -r ingestion-pipeline/requirements.txt`） |
| Node.js | 22 | Homebrew（前端构建） |

---

## 八、关键设计决策

| 决策 | 选择 | 理由 |
|------|------|------|
| 向量数据库 | Qdrant⑤ | 轻量、Docker 一键部署 |
| 全文搜索引擎 | Meilisearch⑧ | 比 ES 轻量，BM25⑨ 算法 |
| Embedding③ | Ollama⑫ 本地 bge-m3⑬ | 无 API 费用，1024 维 |
| LLM② | DeepSeek V4 Flash（云端 API） | 唯一 LLM，性价比高，1M context window⑮ |
| 检索策略 | 向量④ + BM25⑨ 双路 + RRF⑩ 合并(k=60) + LLM 精排 | 语义+关键词互补，精排提升 Top 相关性 |
| 多轮指代消解 | LLM 改写检索问题（请求体可选 `history`） | 追问"它如何…"能检索到正确文档，无状态免会话存储 |
| 引用溯源 | 响应返回 `sources` + 提示词 `[编号]` 引用 | 回答可审计、可定位来源 |
| 忠实度校验 | 回答结束后追加 LLM-as-judge（HIGH/MEDIUM/LOW） | 流式先返回回答再校验；失败明确 UNVERIFIED |
| RAG 评测 | `scripts/rag_eval`：eval_set + 评测脚本 | 量化 Hit@k/MRR/关键词覆盖/忠实度，用于改造前后对比；样本小 + LLM 非确定性导致波动大，需扩样或多轮取均值再判定优劣 |
| **Agent㉒ 模式** | **ReAct㉓ 循环 + HITL㉕ 双重确认** | **自动规划 + 人工兜底** |
| **路由架构** | **三层路由：DomainRouter → ToolRetriever → CapabilityGuard** | **逐层过滤工具空间** |
| **LLM 调用框架** | **LangChain4j 1.17.x OpenAiChatModel** | **原生 tool calling、streaming** |

---

## 九、健壮性保障

| 场景 | 处理方式 |
|------|----------|
| Qdrant⑤ 不可用 | 启动时打警告延迟初始化 |
| Meilisearch⑧ 不可用 | 搜索返回空列表，不中断 |
| Redis 连接断开 | ConversationStore / ConfirmationStore 自动切换 LocalCache |
| DeepSeek API 网络错误 | RestTemplate⑰ 5s 连接超时，重试 1 次 |
| DeepSeek API 限流 (429) | 等待 2s 后重试，最多 2 次 |
| Query 改写失败/为空 | 降级使用原问题 |
| Rerank 解析失败/异常 | 降级保留原 RRF⑩ 顺序 |
| 忠实度校验失败/关闭 | 返回 `verification.status = UNVERIFIED` 并说明原因，不阻断主流程 |
| Qdrant⑤ 旧分片删除失败 | 记录 warn 后继续写入（非致命） |
| 单段落超出分块上限 | Java 摄入按 `rag.chunk.max-chars`（默认 2200）硬切，步长 = max − overlap（默认 300）；章节/页边界不跨段合并 |
