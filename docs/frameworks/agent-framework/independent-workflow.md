---
title: 独立工作流：Schema 与恢复边界
description: 使用不依赖 Graph 的 WorkflowAgent，校验输入输出、恢复挂起执行，并限制子流程递归。
---

# 独立工作流：Schema 与恢复边界

## 基线与依赖

本文对应 [ARGI #372](https://github.com/agentic-ai-java/argi/issues/372) 的 Independent Workflow 项，
仅覆盖已合并的 [#359](https://github.com/agentic-ai-java/argi/pull/359) 和
[#360](https://github.com/agentic-ai-java/argi/pull/360)。核对于 2026-12-22，基于 Core
[f625f6da](https://github.com/agentic-ai-java/argi/tree/f625f6da60c26b280f0df76fbd82285b718e1f7d)，
源码版本为 `2.1.0-RC2-SNAPSHOT`。**源码中可用不等于已经发布到 Maven Central**；
相同 SNAPSHOT 版本也不能证明内容相同。先从此固定提交安装依赖，再运行示例。

| 类型 | 模块 | 包 |
| --- | --- | --- |
| `WorkflowAgent`、`WorkflowDefinition`、`WorkflowRegistry` 和声明式步骤 | `argi-workflow-core` | `io.github.agentic.ai.workflow` |
| 中立 `Agent`、请求、结果与执行上下文 | `argi-agent-api` | `io.github.agentic.ai.agent` |
| 工具、消息与 Runtime 契约 | `argi-api`、`argi-runtime-api` | `io.github.agentic.ai.api`、`io.github.agentic.ai.runtime` |

`argi-workflow-core` 直接解释版本化 `WorkflowDefinition`，实现中立的 `Agent` 接口。
它不会创建或加载 `StateGraph`、`CompiledGraph`、Spring 或 Reactor。已有 Graph 编排位于
`argi-agent-framework`；两种入口独立，本文不混用其 API。

应用只需直接引入 `argi-workflow-core`，其余模块作为传递依赖提供；无需模型、
Extensions BOM、Spring Boot 或供应商凭据。构建时仍须使用应用实际的 `Agent` 和 `Tool` 实现。

## 定义、构建与运行

下面的定义要求首次运行提供字符串 `question`，并要求最终状态中 `answer.text` 是字符串。
`createReviewer()` 和 `context` 是应用代码的占位符；随文 fixture 给出可编译的离线实现。
`reviewer` 不是远程模型或供应商适配器。

```java
import io.github.agentic.ai.agent.Agent;
import io.github.agentic.ai.agent.AgentOutcome;
import io.github.agentic.ai.agent.AgentRequest;
import io.github.agentic.ai.api.chat.ChatMessage;
import io.github.agentic.ai.workflow.WorkflowAgent;
import io.github.agentic.ai.workflow.WorkflowDefinition;
import io.github.agentic.ai.workflow.WorkflowRegistry;
import io.github.agentic.ai.workflow.WorkflowStep;
import java.util.List;
import java.util.Map;

String inputSchema = """
    {"type":"object","properties":{"question":{"type":"string"}},
    "required":["question"]}""";
String outputSchema = """
    {"type":"object","properties":{"answer":{"type":"object",
    "properties":{"text":{"type":"string"}},"required":["text"]}},
    "required":["answer"]}""";

WorkflowDefinition definition = new WorkflowDefinition("review", "1",
    List.of(new WorkflowStep.Agent("answer", "reviewer")), inputSchema, outputSchema, Map.of());
WorkflowRegistry registry = new WorkflowRegistry();
registry.publish(definition);

Agent reviewer = createReviewer(); // 应用自己的 Agent 实现。
WorkflowAgent workflow = WorkflowAgent.builder(definition)
    .agents(Map.of("reviewer", reviewer))
    .registry(registry)
    .build();
AgentRequest request = new AgentRequest(
    List.of(ChatMessage.user("Please review")), Map.of("question", "Ready?"), null);
AgentOutcome outcome = workflow.invoke(request, context).join();
```

`Agent` 步骤的 `outputKey` 默认为步骤 ID。因此此例将整个子 Agent 的 `outputs` map
写入 `answer`，不是仅写入其中某个文本字段。工具步骤同样把结果写入其 `outputKey`。
输入也构成初始状态；输出 schema 校验的是最终完整状态，而非只有最后一个步骤的返回值。

`WorkflowStep.Agent`、`WorkflowStep.Tool`、`WorkflowStep.Subflow` 均遵循 Core 自身的 DSL。
`WorkflowDefinitionParser` 可从 JSON 解析同一 DSL，其中 `inputSchema`/`outputSchema` 是包含
JSON Schema 文档的字符串。构造不可变定义后，`validate()`、`WorkflowAgent.builder()` 和
`registry.publish()` 会执行结构/schema 检查；注册表另外负责版本存储和子流程引用检查。
相同 `id@version` 不能用不同定义替换。

每次调用使用独立的 `AgentExecutionContext`；`invoke` 是异步边界，应处理其
`CompletableFuture`，不要把 `join()` 的包装异常当成业务输出。仓库中的完整 fixture
给出上下文构造、离线子 Agent、失败解包和断言。

## Schema 边界与失败

Schema 使用 **JSON Schema draft 2020-12**，由 `argi-workflow-core` 的 networknt 依赖校验。

| 时机 | 行为 |
| --- | --- |
| 定义校验、builder 或 publish | 拒绝空白、非法 JSON、非 object/boolean 文档及不符合 draft 2020-12 元 schema 的 schema；未声明 schema 保持不校验。 |
| 首次运行 | 在任何步骤、Agent 或工具副作用前校验 `AgentRequest.inputs()`。 |
| 正常完成 | 在发出 `COMPLETED` 前校验整个最终状态；合法挂起不会在每次挂起时进行完成输出校验。 |
| resume | **不重新校验输入**，仍对最终完成状态执行输出校验。 |
| 子流程 | 子定义自身的 schema 仍须有效，但进入子流程时不重新应用其输入或完成输出边界。 |

输入或输出不匹配会抛出 `WorkflowValidationException`，使执行流/`invoke` future 异常终止，
而不是返回一个成功的 `COMPLETED` outcome。`issues()` 提供复用的
`AgentResult.OutputValidationIssue`，包含 `errorCode`、`fieldPath` 和 `message`：
schema 违约为 `SCHEMA_VIOLATION`，状态不能表示为 JSON 时为 `SCHEMA_MALFORMED`。
应按异常类型和结构化 issues 处理，不要依赖异常文案。schema 构建失败则为
`IllegalArgumentException`，发生在执行之前。

例如缺少 `question` 时不会调用任何工具；`answer.text` 为数字时不能得到 `COMPLETED`。
boolean schema `true`/`false` 是合法 schema；`{}` 接受任何 JSON 值，并不表示“未声明”。

## 挂起与连续恢复

子 Agent 返回 `SUSPENDED` 时，工作流在 `AgentOutcome.suspension()` 返回自己的不透明
`resumeToken` 和应用可见的 `prompts`。用**最新一次**挂起结果的 token 发起下一次调用：

```java
AgentOutcome suspended = workflow.invoke(request, firstContext).join();
AgentRequest resume = new AgentRequest(
    List.of(), Map.of(), suspended.suspension().resumeToken());
AgentOutcome next = workflow.invoke(resume, secondContext).join();
```

- 工作流用保存的子 token 恢复子 Agent；每次 resume 只恢复该子 Agent 一次。
- 子 Agent 可以连续多次挂起。每次都用新返回的工作流 token，直到它真正完成。
- 恢复后会继续原步骤之后的步骤；循环中的剩余迭代也会保留。
- 恢复请求可以不携带输入；continuation 持有其状态，因此不要重新发送空输入并期待再次输入校验。
- 最终输出仍须符合 output schema，违规会使该次 resume 异常终止。

此基线的 continuation 保存在该 `WorkflowAgent` **进程内**。token 与 tenant、principal、
run identity 匹配。每次 resume 请求会先通过 `continuations.remove(token)` 取出 continuation，
再检查身份：身份不匹配、恢复执行失败或最终输出校验失败后，也不能重试同一个 token。
它不是跨进程持久化 checkpoint、认证凭证或永久可重放句柄。
恢复应复用同一个 workflow 实例和相同的可信 run 身份，并由应用负责身份认证、token 保管、
超时及持久化协调。并行分支内挂起和崩溃后的 durable recovery 不属于这两个 PR 提供的保证。

## 子流程环与深度

`WorkflowStep.Subflow(id, workflowId, version)` 通过注册表解析 `id@version`，
并与父流程共享本次运行的输入和状态。环检测与深度限制是两层防御：

1. **发布时**：`WorkflowRegistry.publish` 对当前可解析的引用图拒绝直接/间接环，错误包含闭合链。
   尚未发布的目标是合法的 forward reference；之后发布使其闭合的定义时会被拒绝。
   单独调用 builder 不会替代注册表的发布图检查。
2. **运行时**：当前调用链再次进入相同 `id@version` 会抛出
   `WorkflowSubflowRecursionException`。无环但过深的链也以同一领域异常终止，而非 `StackOverflowError`。

默认 `subflowMaxDepth` 为 **16 个嵌套子流程入口**（根定义不计入此数），可用
`WorkflowAgent.builder(root).subflowMaxDepth(2)` 调低；配置必须至少为 1。
深度异常的 `chain()` 包含根定义、已进入的子流程和被拒绝的引用；环异常则包含闭合环段，
根定义若不在该环内便不会出现在 `chain()` 中。
例如上限为 2 时，`root -> middle -> inner -> leaf` 在试图进入 `leaf` 时失败。

“当前调用链”不是“曾经用过”：同一子流程的顺序复用和不同并行分支中的复用是合法的。
不同版本的同一工作流 ID 是不同节点。允许 forward reference 不代表缺失目标可以运行；
未解析的 `id@version` 在运行时仍以 `workflow version is not published` 失败。

## 离线复现与限制

`examples/independent-workflow` 中的 fixture 不调用模型、供应商或网络服务。
首次解析 Maven 插件和依赖后，第二次使用 `-o`：

```bash
# Core 固定提交 checkout，JDK 17+ / Maven 3.9.1+
mvn -B -pl :argi-workflow-core -am install -DskipTests -Dcheckstyle.skip -Dspring-javaformat.skip

# website checkout
mvn -B -f examples/independent-workflow/pom.xml compile exec:java
mvn -B -o -f examples/independent-workflow/pom.xml compile exec:java
```

示例断言非法 schema 在 publish/build 被拒绝、输入失败时工具调用为零、合法输出可完成、
非法输出会失败、连续两次挂起后仍执行后续步骤、resume 的输入/输出边界、直接/间接环、
可配置深度，以及子流程不重复拦截父级输入。断言、环境、精确命令和验证记录见示例 README。

本文不宣称真实模型、持久化恢复、并行分支内挂起、恰好一次副作用或 Graph API
已经由该 fixture 验证；它们不属于 #359/#360 的本文范围。

## 验证映射与限制

| 内容 | 离线 fixture | 固定 Core 提交的测试 |
| --- | --- | --- |
| 定义、发布与运行 | 真实 `WorkflowRegistry` 与 `WorkflowAgent`，应用提供离线 `Agent`、`Tool`。 | `WorkflowCoreTest` 覆盖 JSON parser 及条件、循环、并行步骤。 |
| 输入/输出 Schema 与失败 | 构建/publish 拒绝、输入失败零工具副作用、输出失败、resume 边界。 | `WorkflowSchemaContractTest`。 |
| 连续挂起与身份 | 两次挂起后继续后续步骤；不同 `runId` 拒绝并消耗 token。 | `WorkflowSchemaContractTest`；身份断言由本 fixture 补充。 |
| 子流程环、深度与共享状态 | 直接/间接环、forward reference、配置深度、子流程不重复拦截输入。 | `WorkflowSubflowBoundaryTest` 另覆盖默认深度 16、顺序/并行复用和取消。 |
| 循环 DSL | 不在 fixture 中执行。 | `WorkflowSchemaContractTest` 验证循环中两次挂起后保留剩余迭代。 |

上述测试均针对 `argi-workflow-core`；不把 Graph 引擎或其他 Agent 模块的测试当作本文实现的验证。
离线通过不代表真实模型、外部工具、持久化服务或多副本部署已经验证。

## 源码依据

- [WorkflowAgent](https://github.com/agentic-ai-java/argi/blob/f625f6da60c26b280f0df76fbd82285b718e1f7d/argi-orchestration/argi-workflow-core/src/main/java/io/github/agentic/ai/workflow/WorkflowAgent.java)
- [WorkflowDefinitionValidator](https://github.com/agentic-ai-java/argi/blob/f625f6da60c26b280f0df76fbd82285b718e1f7d/argi-orchestration/argi-workflow-core/src/main/java/io/github/agentic/ai/workflow/WorkflowDefinitionValidator.java)
- [WorkflowRegistry](https://github.com/agentic-ai-java/argi/blob/f625f6da60c26b280f0df76fbd82285b718e1f7d/argi-orchestration/argi-workflow-core/src/main/java/io/github/agentic/ai/workflow/WorkflowRegistry.java)
- [Schema contract tests](https://github.com/agentic-ai-java/argi/blob/f625f6da60c26b280f0df76fbd82285b718e1f7d/argi-orchestration/argi-workflow-core/src/test/java/io/github/agentic/ai/workflow/WorkflowSchemaContractTest.java)
- [Subflow boundary tests](https://github.com/agentic-ai-java/argi/blob/f625f6da60c26b280f0df76fbd82285b718e1f7d/argi-orchestration/argi-workflow-core/src/test/java/io/github/agentic/ai/workflow/WorkflowSubflowBoundaryTest.java)
