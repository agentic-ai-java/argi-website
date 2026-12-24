---
title: Strict tool state mode
description: Enable strictToolState(true) to give tools a recursive read-only state view, unconditionally discard patches from failed calls, and require explicit merge strategies for multi-writer parallel keys.
---

# Strict tool state mode

## Baseline and dependencies

This guide covers the **Strict tool state** item in
[ARGI #372](https://github.com/agentic-ai-java/argi/issues/372), verified on
2026-12-23 against Core
[`f625f6da6`](https://github.com/agentic-ai-java/argi/tree/f625f6da60c26b280f0df76fbd82285b718e1f7d)
(including merged [#265](https://github.com/agentic-ai-java/argi/pull/265) and
[#334](https://github.com/agentic-ai-java/argi/pull/334)). The source version is
`2.1.0-RC2-SNAPSHOT`: **availability in source does not mean Maven Central
publication**, and a matching SNAPSHOT version does not pin exact contents.
Install `argi-agent-core` from that commit before running the example.

| Type | Module | Package |
| --- | --- | --- |
| `StateIsolation`, `ToolUpdateUnit`, `StrictPatchAdmission`, `StrictMergeRules` | `argi-agent-core` | `io.github.agentic.ai.agent.tool.patch.strict` |
| `ToolContextPatchPolicy`, `ToolContextPatchSpec`, `ToolContextPatchViolationException` | `argi-agent-core` | `io.github.agentic.ai.agent.tool.patch` |
| `ReActAgent`, `ToolContextPatchProvider` | `argi-agent-core` | `io.github.agentic.ai.agent.react` |
| `AgentToolNode` | `argi-agent-framework` | `io.github.agentic.ai.agent.orchestration.node` |

`strictToolState` defaults to **`false`** (legacy behavior) and is opt-in.

## Enabling strict mode

Enable it on the standalone `ReActAgent` builder:

```java
ReActAgent agent = ReActAgent.builder(chatClient)
    .tools(toolRegistry)
    .patchPolicy(patchPolicy) // optional; strict hard rules still apply when null
    .strictToolState(true)
    .build();
```

`AgentToolNode.Builder` on the graph path exposes the same `strictToolState(true)` option.

## Core semantics

### 1. Recursive read-only views (nested isolation)

Historically, tools received a live state map (or a shallow snapshot), allowing
mutations to nested `List` or `Map` values outside the patch channel. When
`strictToolState(true)` is enabled, `StateIsolation.readOnlyView(state)` builds
the tool-visible view:

- Every `List` and `Map` reached through `List`/`Map` nesting at any depth is wrapped over a private backing behind an unmodifiable facade, rejecting mutations with `UnsupportedOperationException`.
- An `IdentityHashMap` tracks wrapped containers, so repeated or cyclic references reuse the same wrapper and terminate.
- Later mutations to the caller's underlying containers do not surface through an outstanding view.
- **Boundary**: scalars, arrays, business objects, and other collection types pass through unchanged; their mutability is outside strict mode's declared boundary.
- **Durable-mode note**: when `durable != null`, standalone `ReActAgent` copies the top-level map into a mutable `LinkedHashMap` solely to attach `DurableSession.TASK_IDENTITY_ATTRIBUTE`; nested `List` and `Map` values remain wrapped and unmodifiable.

### 2. Patch admission and unconditional failure discard

Each tool call's outcome and state patch are paired as a
`ToolUpdateUnit(toolName, resultOk, patch)` and passed through
`StrictPatchAdmission.admit(policy, unit)`:

1. Empty patches return `true`.
2. When `resultOk` is `false` (error result, rejection, cancellation, or timeout), the patch is **always discarded** (`false`), even if `ToolContextPatchPolicy.discardPatchOnFailedResult(false)` is set, and never escalates to `ABORT_RUN`. The tool result message still reaches the conversation so the model sees the failure.
3. With a `null` policy, remaining patches return `true`. With a policy, patches are validated against reserved keys and the tool's `ToolContextPatchSpec`, either discarding the whole patch (default `DISCARD_PATCH`) or throwing `ToolContextPatchViolationException` (`ABORT_RUN`).

### 3. Deterministic merges and parallel conflict checks

Merge behavior differs by runtime path as implemented in source:

- **Standalone `ReActAgent`**: tools run sequentially against an invocation-local output map, so admitted patches apply via `state.putAll(patch)` (last-write-wins).
- **Graph path (`AgentToolNode`)**:
  - Sequential execution merges admitted patches through the declared `KeyStrategy` map when `strictToolState(true)` is enabled, matching parallel execution.
  - Parallel execution calls `StrictMergeRules.checkUndeclaredConflicts(admittedPatches, strategyKeys)` so any key written by multiple tools without a declared merge strategy fails with `UNDECLARED_CONFLICT` (discarding the conflicting patches or throwing under `ABORT_RUN`). Single-writer keys keep the default replace behavior.

## Offline example and limitations

The runnable example lives in `examples/strict-tool-state/` and verifies nested
and cyclic read isolation, failure discard vs. `ABORT_RUN`, `UNDECLARED_CONFLICT`
detection, and standalone `ReActAgent.invoke(...)` with `strictToolState(true)`.

Limitations:
- Uses a scripted `ChatClient`; no live LLM provider is called.
- Depends only on `argi-agent-core`, so graph-path `AgentToolNode` `KeyStrategy` merges and parallel conflict retries are covered by upstream `AgentToolNodeStrictToolStateTest` and `AgentToolNodeSequentialStateIsolationTest` rather than executed in the example main class.
