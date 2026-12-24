---
title: 严格工具状态模式
description: 开启 strictToolState(true) 后，为工具提供递归只读状态视图、强制丢弃失败调用的 patch，并要求并行多写键显式声明合并策略。
---

# 严格工具状态模式

## 基线与依赖

本文对应 [ARGI #372](https://github.com/agentic-ai-java/argi/issues/372) 的 strict tool state 项，
核对于 2026-12-23，基于 Core
[`f625f6da6`](https://github.com/agentic-ai-java/argi/tree/f625f6da60c26b280f0df76fbd82285b718e1f7d)
（包含已合并的 [#265](https://github.com/agentic-ai-java/argi/pull/265) 和
[#334](https://github.com/agentic-ai-java/argi/pull/334)）。源码版本为
`2.1.0-RC2-SNAPSHOT`：**源码中可用不等于已发布到 Maven Central**，相同 SNAPSHOT 版本号也不能代替固定提交。
运行随文示例前请先从该提交安装 `argi-agent-core`。

| 类型 | 模块 | 包 |
| --- | --- | --- |
| `StateIsolation`、`ToolUpdateUnit`、`StrictPatchAdmission`、`StrictMergeRules` | `argi-agent-core` | `io.github.agentic.ai.agent.tool.patch.strict` |
| `ToolContextPatchPolicy`、`ToolContextPatchSpec`、`ToolContextPatchViolationException` | `argi-agent-core` | `io.github.agentic.ai.agent.tool.patch` |
| `ReActAgent`、`ToolContextPatchProvider` | `argi-agent-core` | `io.github.agentic.ai.agent.react` |
| `AgentToolNode` | `argi-agent-framework` | `io.github.agentic.ai.agent.orchestration.node` |

`strictToolState` 默认是 **`false`**（保持历史行为），需要显式开启。

## 启用方式

在独立 `ReActAgent` 上通过 builder 开启：

```java
ReActAgent agent = ReActAgent.builder(chatClient)
    .tools(toolRegistry)
    .patchPolicy(patchPolicy) // 可选；不配时仍执行严格模式的硬规则
    .strictToolState(true)
    .build();
```

图执行路径的 `AgentToolNode.Builder` 也提供同名方法 `strictToolState(true)`。

## 三条核心语义

### 1. 递归只读视图（嵌套隔离）

历史行为把可变状态 map（或浅拷贝）直接传给工具，工具可以修改嵌套的 `List` / `Map` 绕过 patch 通道。
开启 `strictToolState(true)` 后，引擎通过 `StateIsolation.readOnlyView(state)` 构造工具可见状态：

- 对任意嵌套深度的 `List` 和 `Map`，基于私有 backing 包装为不可修改视图，写入时抛 `UnsupportedOperationException`。
- 使用 `IdentityHashMap` 记录已包装容器，重复引用或环状结构复用同一包装实例，不会无限递归。
- 后续对底层容器的结构修改不会泄漏到已发出的只读视图。
- **边界**：标量、数组、业务对象以及其他集合类型原样透传，它们自身的可变性不在严格模式承诺范围内。
- **durable 模式说明**：独立 `ReActAgent` 在 `durable != null` 时，会把顶层 map 复制进一个新的可变 `LinkedHashMap` 以写入 `DurableSession.TASK_IDENTITY_ATTRIBUTE`；嵌套的 `List` / `Map` 仍保持只读包装。

### 2. Patch 准入与失败丢弃

每次工具调用的结果和 patch 被绑定为一个 `ToolUpdateUnit(toolName, resultOk, patch)`，统一交给
`StrictPatchAdmission.admit(policy, unit)` 决定是否允许合入：

1. 空 patch 直接返回 `true`。
2. `resultOk == false`（工具返回错误结果、被拒绝、取消或超时）时**无条件返回 `false`**，丢弃整个 patch。即使 `ToolContextPatchPolicy.discardPatchOnFailedResult(false)` 也不会保留，且**不会**升级为 `ABORT_RUN`。工具的错误消息仍会进入对话，方便模型看到失败原因。
3. 未配置 `policy` 时返回 `true`；配置了 `policy` 时按保留键与工具声明的 `ToolContextPatchSpec` 校验。违规时按 `ViolationPolicy` 整批丢弃（默认 `DISCARD_PATCH`）或抛出 `ToolContextPatchViolationException`（`ABORT_RUN`）。

### 3. 确定性合并与并行冲突检查

不同执行路径的合并规则按实际源码区分：

- **独立 `ReActAgent`**：工具按顺序执行，状态是单次调用内的输出 map，通过准入的 patch 直接执行 `state.putAll(patch)`（后写覆盖）。
- **图路径 `AgentToolNode`**：
  - 顺序执行：开启 `strictToolState(true)` 后按声明的 `KeyStrategy` 合并，与并行模式保持一致。
  - 并行执行：调用 `StrictMergeRules.checkUndeclaredConflicts(admittedPatches, strategyKeys)` 检查被多个工具同时写入的键。没有声明合并策略的多写键会触发 `UNDECLARED_CONFLICT`（按 `ViolationPolicy` 丢弃对应 patch 或抛异常）；仅被单个工具写入的键保留默认替换语义。

## 离线示例与限制

可运行示例位于 `examples/strict-tool-state/`，覆盖嵌套/环状只读视图、失败丢弃与违规抛出、`UNDECLARED_CONFLICT` 判定以及真实 `ReActAgent.invoke(...)` 在 `strictToolState(true)` 下的行为。

限制说明：
- 示例仅使用固定脚本 `ChatClient`，不连接真实模型服务。
- 示例依赖 `argi-agent-core`，直接验证独立 `ReActAgent` 与 `strict` 包契约；图路径 `AgentToolNode` 的 `KeyStrategy` 合并和并行冲突循环由上游 `AgentToolNodeStrictToolStateTest` 与 `AgentToolNodeSequentialStateIsolationTest` 覆盖。
