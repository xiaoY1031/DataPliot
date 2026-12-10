# DataPilot

> 面向 MySQL 的安全、可审计数据分析 Agent，让用户可以用自然语言完成数据探索、只读查询、统计分析和报告生成。

DataPilot 基于 Spring Boot 构建，通过 OpenAI Chat Completions 兼容模型驱动工具调用。它会先理解数据库结构，再执行受控的只读 SQL，并可按需调用 Python 完成进一步分析或生成图表。

当前版本：`0.0.1-SNAPSHOT`。

## 核心能力

| 能力 | 说明 |
| --- | --- |
| 自然语言分析 | 通过多轮 Agent 循环理解问题、选择工具、汇总结果并生成回答 |
| 数据库探索 | 支持表清单、表结构、Schema 搜索和受限样本数据查看 |
| 安全只读 SQL | 仅接受可明确验证为安全的单条 `SELECT`，阻止写入、锁表、跨库访问和危险函数 |
| 敏感字段保护 | 可拒绝高敏字段，并对手机号、邮箱、身份证号等字段进行脱敏 |
| 分析技能 | 内置数据库探索、数据分析和报告生成技能，可通过 Markdown 扩展 |
| Python 分析 | 可选启用 `pandas`、`NumPy`、`SciPy` 分析执行器 |
| 图表生成 | 可选生成柱状图、折线图、散点图、直方图和箱线图，并以 PNG 工件返回 |
| 任务上下文 | 使用 `X-Task-Id` 延续多轮对话，并提供工具调用轨迹查询 |
| MCP 接入 | 可选暴露无状态 MCP HTTP 端点；默认关闭 |

## 工作流程

```mermaid
flowchart LR
    A[用户或应用] --> B[REST API / MCP]
    B --> C[Agent Runtime]
    C <--> D[OpenAI 兼容 LLM]
    C --> E[Tool Executor]
    E --> F[Security Gateway]
    F --> G[(MySQL)]
    E --> H[Skills]
    E --> I[Python 分析 / 图表]
    I --> J[PNG 工件]
```

所有数据库和分析工具都通过统一安全网关执行，授权、SQL 校验、敏感字段策略和审计记录不会交给模型自行决定。

## 技术栈

- Java 17
- Spring Boot 3.5
- Maven
- MySQL Connector/J
- JSqlParser
- MCP Java SDK
- 可选：Python、pandas、NumPy、SciPy、Matplotlib

## 快速开始

### 1. 环境要求

- JDK 17
- Maven 3.9 或更高版本
- 一个支持 `/chat/completions` 和工具调用的 OpenAI 兼容模型服务
- 可访问的 MySQL 实例
- Python 3.10 或更高版本，仅在启用 Python 分析或图表时需要

### 2. 配置环境变量

PowerShell 示例：

```powershell
$env:LLM_API_KEY="your-api-key"
$env:LLM_BASE_URL="https://api.deepseek.com"
$env:LLM_MODEL="your-model"

$env:DATAPILOT_DB_HOST="localhost"
$env:DATAPILOT_DB_PORT="3306"
$env:DATAPILOT_DB_NAME="your_database"
$env:DATAPILOT_DB_USERNAME="readonly_user"
$env:DATAPILOT_DB_PASSWORD="your_password"
```

建议为 DataPilot 使用仅具备目标业务库读取权限的独立数据库账号。

### 3. 启动服务

```powershell
mvn spring-boot:run
```

默认监听 `http://localhost:8082`。

### 4. 发起分析请求

```bash
curl -i -X POST "http://localhost:8082/api/chat" -H "Content-Type: application/json" -d "{\"message\":\"列出数据库中的表，并说明哪些表可能与订单分析有关\"}"
```

响应正文示例：

```json
{
  "answer": "..."
}
```

响应头中的 `X-Task-Id` 用于延续同一个分析任务：

```bash
curl -i -X POST "http://localhost:8082/api/chat" -H "Content-Type: application/json" -H "X-Task-Id: <task-id>" -d "{\"message\":\"继续分析最近 30 天的订单趋势\"}"
```

任务状态目前保存在应用进程内，服务重启后不会保留。

## API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/api/chat` | 提交自然语言问题；可通过 `X-Task-Id` 延续任务 |
| `GET` | `/api/trace/{taskId}` | 查询指定任务的工具调用轨迹 |
| `GET` | `/api/artifacts/charts/{artifactId}` | 获取已生成且未过期的 PNG 图表；仅在图表功能开启时可用 |
| `POST` | `/mcp` | 无状态 MCP 端点；仅在 MCP 功能开启时注册 |

聊天接口请求体：

```json
{
  "message": "按月统计今年销售额，并指出变化最大的月份"
}
```

## 主要配置

完整默认配置位于 [`src/main/resources/application.yml`](src/main/resources/application.yml)。

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `LLM_API_KEY` | 空 | 模型 API 密钥，调用聊天接口时必填 |
| `LLM_BASE_URL` | `https://api.deepseek.com` | OpenAI 兼容 API 根地址 |
| `LLM_MODEL` | `deepseek-flash` | 模型名称 |
| `DATAPILOT_DB_HOST` | `localhost` | MySQL 主机 |
| `DATAPILOT_DB_PORT` | `3306` | MySQL 端口 |
| `DATAPILOT_DB_NAME` | 空 | 允许分析的业务数据库 |
| `DATAPILOT_DB_USERNAME` | 空 | 数据库用户名 |
| `DATAPILOT_DB_PASSWORD` | 空 | 数据库密码 |
| `DATAPILOT_SKILLS_DIR` | `skills` | 技能目录 |
| `DATAPILOT_POLICY_LOCATION` | `classpath:datapilot-security-policy.yml` | 安全策略文件位置 |
| `DATAPILOT_PYTHON_ENABLED` | `false` | 是否启用 Python 分析 |
| `DATAPILOT_PYTHON_EXECUTABLE` | 空 | Python 可执行文件路径 |
| `DATAPILOT_CHART_ENABLED` | `false` | 是否启用图表生成 |
| `DATAPILOT_CHART_DIR` | 空 | 图表工件输出目录 |
| `DATAPILOT_MCP_ENABLED` | `false` | 是否启用 MCP 端点 |
| `DATAPILOT_MCP_ENDPOINT` | `/mcp` | MCP HTTP 路径 |
| `SPRING_PROFILES_ACTIVE` | `development` | Spring Profile；生产环境必须显式设为 `production` |

数据库不可用时应用仍可启动，但数据库相关分析会失败并返回明确错误。

## 启用 Python 分析与图表

本地开发环境可创建独立虚拟环境：

```powershell
python -m venv .venv
.\.venv\Scripts\Activate.ps1
python -m pip install pandas numpy scipy matplotlib

$env:DATAPILOT_PYTHON_EXECUTABLE=(Resolve-Path ".\.venv\Scripts\python.exe")
$env:DATAPILOT_PYTHON_ENABLED="true"
$env:DATAPILOT_CHART_ENABLED="true"
$env:DATAPILOT_CHART_DIR=(Join-Path (Get-Location) ".datapilot\charts")
```

本地进程执行后端只用于开发环境，不是生产级 Python 沙箱。生产环境启用 Python 或图表前，必须提供受信任的隔离执行后端。

## 安全设计

- 数据库查询只允许单条、可解析且可证明安全的 `SELECT`。
- 禁止修改数据、修改 Schema、修改会话或事务、锁定查询、文件访问和危险函数。
- 禁止访问当前配置数据库之外的对象，也禁止分析 MySQL 系统库。
- SQL 投影阶段拒绝高敏字段，并按策略对指定字段脱敏。
- 查询结果、图表输入、输出大小、执行时间和工件数量均设有上限。
- 工具执行经过 Principal、Policy、Datasource 和 Operation 多层授权。
- 工具调用轨迹会清理敏感内容，可通过任务接口审计。
- Python、图表和 MCP 默认关闭。

默认开发策略位于 [`src/main/resources/datapilot-security-policy.yml`](src/main/resources/datapilot-security-policy.yml)。生产部署要求见 [`PRODUCTION_DEPLOYMENT.md`](PRODUCTION_DEPLOYMENT.md)。

## MCP

MCP 默认关闭。仅在可信本地开发环境中，可通过以下配置启用：

```powershell
$env:DATAPILOT_MCP_ENABLED="true"
$env:DATAPILOT_MCP_ENDPOINT="/mcp"
```

默认 Host 和 Origin 白名单仅允许 localhost。当前 MCP 接口尚未接入生产身份认证，不应直接暴露到公网。

## 技能扩展

技能存放在 `skills/<skill-name>/SKILL.md`，当前内置：

- `database-exploration`：数据库结构探索与样本检查
- `data-analysis`：指标计算、质量检查和统计分析
- `report-generation`：面向业务的分析报告组织与校验

新增技能时，创建对应目录与 `SKILL.md`，并确保技能描述、适用场景、工作流程和输出约束清晰。技能在运行时由 `load_skill` 工具按需加载。

## 项目结构

```text
.
├── src/main/java/com/example/harness
│   ├── agent/          # Agent 循环与运行时
│   ├── controller/     # REST API
│   ├── llm/            # OpenAI 兼容模型客户端
│   ├── mcp/            # MCP HTTP 接入
│   ├── security/       # 身份、策略、授权、审计与安全网关
│   ├── skill/          # 技能加载系统
│   ├── task/           # 多轮任务状态
│   ├── tool/           # 数据库、Python、图表等工具
│   └── trace/          # 工具调用轨迹
├── src/main/resources
│   ├── application.yml
│   ├── datapilot-security-policy.yml
│   ├── prompts/
│   └── python/
├── skills/             # 内置分析技能
├── evaluation/         # 评测用例与基线
├── scripts/evaluation/ # 回归评测脚本
└── src/test/           # 单元、集成与安全测试
```

## 开发与验证

运行全部测试：

```powershell
mvn test
```

构建可执行包：

```powershell
mvn clean package
java -jar target/coding-harness-0.0.1-SNAPSHOT.jar
```

评测脚本位于 `scripts/evaluation/`，覆盖数据库探索、SQL 正确性、安全边界、结果一致性和回归场景。

## 生产部署

生产环境至少需要：

```text
SPRING_PROFILES_ACTIVE=production
DATAPILOT_PYTHON_ENABLED=false
DATAPILOT_CHART_ENABLED=false
```

在生产模式下，应用要求接入可信身份来源，并对不安全的本地 Python 执行后端采用失败关闭策略。部署前请完整阅读 [`PRODUCTION_DEPLOYMENT.md`](PRODUCTION_DEPLOYMENT.md)，并按实际环境收紧数据库权限、安全策略、网络边界和日志访问权限。

## 项目状态

DataPilot 当前仍处于迭代阶段。接口、配置项和内置技能可能随版本演进；升级前请运行完整测试与评测套件。
