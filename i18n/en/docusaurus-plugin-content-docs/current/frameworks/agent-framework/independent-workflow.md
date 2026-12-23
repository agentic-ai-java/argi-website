---
title: "Independent Workflow: schema and resume boundaries"
description: Use WorkflowAgent without Graph, validate inputs and outputs, resume suspended runs, and bound subflow recursion.
---

# Independent Workflow: schema and resume boundaries

## Baseline and dependencies

This guide covers only the Independent Workflow item of
[ARGI #372](https://github.com/agentic-ai-java/argi/issues/372), based on merged
[#359](https://github.com/agentic-ai-java/argi/pull/359) and
[#360](https://github.com/agentic-ai-java/argi/pull/360). Verified on 2026-12-22 against Core
[f625f6da](https://github.com/agentic-ai-java/argi/tree/f625f6da60c26b280f0df76fbd82285b718e1f7d),
whose source version is `2.1.0-RC2-SNAPSHOT`. **Source availability does not imply Maven Central
publication**, and an identical SNAPSHOT version does not identify identical source. Install
dependencies from this pinned commit before running the example.

| Type | Module | Package |
| --- | --- | --- |
| `WorkflowAgent`, `WorkflowDefinition`, `WorkflowRegistry` and declarative steps | `argi-workflow-core` | `io.github.agentic.ai.workflow` |
| Neutral `Agent`, requests, outcomes and execution context | `argi-agent-api` | `io.github.agentic.ai.agent` |
| Tool, message and Runtime contracts | `argi-api`, `argi-runtime-api` | `io.github.agentic.ai.api`, `io.github.agentic.ai.runtime` |

`argi-workflow-core` interprets a versioned `WorkflowDefinition` directly and implements the neutral
`Agent` interface. It does not create or load `StateGraph`, `CompiledGraph`, Spring, or Reactor.
Existing Graph orchestration lives in `argi-agent-framework`; the two entry points are independent,
and this guide does not mix their APIs.

Applications depend directly only on `argi-workflow-core`; the other modules arrive transitively.
No model, Extensions BOM, Spring Boot, or provider credential is required. Applications still supply
their actual `Agent` and `Tool` implementations when constructing the workflow.

## Define, build, and run

This definition requires a string `question` on a fresh run and a string `answer.text` in the
final state. `createReviewer()` and `context` are placeholders for application code; the accompanying
fixture supplies compilable offline implementations. `reviewer` is not a remote model or provider adapter.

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

Agent reviewer = createReviewer(); // The application's Agent implementation.
WorkflowAgent workflow = WorkflowAgent.builder(definition)
    .agents(Map.of("reviewer", reviewer))
    .registry(registry)
    .build();
AgentRequest request = new AgentRequest(
    List.of(ChatMessage.user("Please review")), Map.of("question", "Ready?"), null);
AgentOutcome outcome = workflow.invoke(request, context).join();
```

An Agent step's `outputKey` defaults to its step ID. This example therefore stores the child
Agent's entire `outputs` map under `answer`, not just one of its text fields. Tool steps likewise
store their results under their `outputKey`. Inputs also form the initial state; the output
schema describes the complete final state, not only the last step's return value.

`WorkflowStep.Agent`, `WorkflowStep.Tool`, and `WorkflowStep.Subflow` follow Core's own DSL.
`WorkflowDefinitionParser` can parse the same DSL from JSON, with `inputSchema` and `outputSchema`
represented as strings containing JSON Schema documents. Once an immutable definition is built,
`validate()`, `WorkflowAgent.builder()`, and `registry.publish()` perform structural/schema checks;
the registry additionally handles version storage and subflow-reference checks. A different
definition cannot replace an existing `id@version`.

Use a separate `AgentExecutionContext` for each invocation. `invoke` is asynchronous, so handle
its `CompletableFuture` and unwrap failures rather than treating `join()` wrappers as business
output. The complete fixture shows context construction, an offline child Agent, error unwrapping,
and assertions.

## Schema boundaries and failures

Schemas use **JSON Schema draft 2020-12**, validated by the networknt dependency of
`argi-workflow-core`.

| Boundary | Behavior |
| --- | --- |
| Definition validation, builder, or publish | Rejects blank values, invalid JSON, non-object/boolean documents, and schemas violating the draft 2020-12 meta-schema. No declared schema means no corresponding validation. |
| Fresh run | Validates `AgentRequest.inputs()` before any step, Agent, or tool side effect. |
| Successful completion | Validates the entire final state before emitting `COMPLETED`; a valid suspension is not checked as a completed output at every suspension. |
| Resume | **Does not revalidate inputs**, but still validates output before final completion. |
| Subflow | The child definition's schemas must still be valid, but its input/output completion boundaries are not reapplied on entry into the parent run. |

An input or output mismatch throws `WorkflowValidationException`, terminating the stream/`invoke`
future exceptionally instead of returning a successful `COMPLETED` outcome. `issues()` exposes
reused `AgentResult.OutputValidationIssue` values with `errorCode`, `fieldPath`, and `message`:
`SCHEMA_VIOLATION` for schema mismatches and `SCHEMA_MALFORMED` when state cannot be represented
as JSON. Handle the exception type and structured issues rather than parsing exception text.
Invalid schema construction fails earlier with `IllegalArgumentException`.

For example, a missing `question` invokes no tools, and a numeric `answer.text` cannot produce
`COMPLETED`. Boolean schemas `true` and `false` are valid; `{}` accepts any JSON value and is not
the same as leaving the schema undeclared.

## Suspend and resume repeatedly

When a child Agent returns `SUSPENDED`, the workflow returns its own opaque `resumeToken` and
application-visible `prompts` in `AgentOutcome.suspension()`. Resume with the token from the
**latest** suspended outcome:

```java
AgentOutcome suspended = workflow.invoke(request, firstContext).join();
AgentRequest resume = new AgentRequest(
    List.of(), Map.of(), suspended.suspension().resumeToken());
AgentOutcome next = workflow.invoke(resume, secondContext).join();
```

- The workflow uses the stored child token to resume that child exactly once per resume.
- A child may suspend repeatedly. Use each new workflow token until the child actually completes.
- Steps after the suspended step still run after resumption, as do remaining loop iterations.
- A resume request can have no inputs because the continuation owns the state. Do not expect an
  empty resume input map to trigger the fresh-run input boundary again.
- Final output must still satisfy the output schema; a violation terminates that resume exceptionally.

At this baseline, continuations live **in the memory of this `WorkflowAgent` instance**. Tokens
match tenant, principal, and run identity. Every resume request first removes the continuation
through `continuations.remove(token)` and only then checks identity. An identity mismatch,
failed resumed execution, or final output violation therefore also consumes the token; it cannot
be retried. Tokens are not durable cross-process checkpoints, authentication credentials, or
permanently replayable handles. Reuse the same workflow instance and trusted run identity; the
application remains responsible for authentication, token custody, timeouts, and durable
coordination. Suspension inside parallel branches and crash recovery are not guarantees supplied
by these two PRs.

## Subflow cycles and depth

`WorkflowStep.Subflow(id, workflowId, version)` resolves an `id@version` through the registry and
shares the parent run's inputs and state. Cycle detection and depth bounds are two layers:

1. **At publish:** `WorkflowRegistry.publish` rejects direct and indirect cycles in the currently
   resolvable reference graph, including the closed chain in the error. An unpublished target is
   a legal forward reference; a later definition that closes the cycle is rejected. Calling the
   builder alone does not replace this registry graph check.
2. **At run:** re-entering the same `id@version` on the current call chain throws
   `WorkflowSubflowRecursionException`. An acyclic but excessive chain fails with the same domain
   exception rather than `StackOverflowError`.

The default `subflowMaxDepth` is **16 nested subflow entries**, excluding the root definition.
Lower it with `WorkflowAgent.builder(root).subflowMaxDepth(2)`; the value must be at least 1.
A depth exception's `chain()` includes the root, entered subflows, and refused reference. A cycle
exception contains the closed cycle segment; it omits a root that is not part of that cycle. With
a limit of 2, `root -> middle -> inner -> leaf` fails when trying to enter `leaf`.

The check concerns the current call path, not every previous use. Sequential reuse and reuse in
different parallel branches are legal. Different versions of one workflow ID are different nodes.
A legal forward reference does not make a missing target runnable: an unresolved `id@version`
still fails at run time with `workflow version is not published`.

## Offline reproduction and limits

The fixture in `examples/independent-workflow` calls no model, provider, or network service.
After the initial Maven plugin/dependency resolution, rerun it with `-o`:

```bash
# Pinned Core checkout; JDK 17+ / Maven 3.9.1+
mvn -B -pl :argi-workflow-core -am install -DskipTests -Dcheckstyle.skip -Dspring-javaformat.skip

# Website checkout
mvn -B -f examples/independent-workflow/pom.xml compile exec:java
mvn -B -o -f examples/independent-workflow/pom.xml compile exec:java
```

The assertions cover schema rejection at publish/build, zero tool calls on input failure, valid
completion, output violations, remaining steps after two suspensions, resume input/output
boundaries, direct/indirect cycles, configurable depth, and no duplicate child input gate inside
a parent run. See the example README for assertions, environment, exact commands, and validation
record.

This guide does not claim that the fixture verifies live models, durable recovery, suspension
inside parallel branches, exactly-once side effects, or Graph APIs. Those are outside this
guide for PRs #359/#360.

## Coverage and limits

| Topic | Offline fixture | Tests at the pinned Core commit |
| --- | --- | --- |
| Define, publish and run | Real `WorkflowRegistry` and `WorkflowAgent` with application-supplied offline `Agent` and `Tool`. | `WorkflowCoreTest` covers the JSON parser and condition, loop and parallel steps. |
| Input/output schemas and failures | Rejection at build/publish, zero tool effects on input failure, output failure and resume boundaries. | `WorkflowSchemaContractTest`. |
| Repeated suspension and identity | Continuation to following steps after two suspensions; a different `runId` is rejected and consumes the token. | `WorkflowSchemaContractTest`; this fixture adds the identity assertions. |
| Subflow cycles, depth and shared state | Direct/indirect cycles, forward references, configured depth and no duplicate child input gate. | `WorkflowSubflowBoundaryTest` also covers the default depth of 16, sequential/parallel reuse and cancellation. |
| Loop DSL | Not executed by this fixture. | `WorkflowSchemaContractTest` verifies remaining iterations after two suspensions inside a loop. |

These tests target `argi-workflow-core`; tests of the Graph engine or other Agent modules are not
validation of this implementation. Offline success does not verify live models, external tools,
durable services or multi-replica deployment.

## Source references

- [WorkflowAgent](https://github.com/agentic-ai-java/argi/blob/f625f6da60c26b280f0df76fbd82285b718e1f7d/argi-orchestration/argi-workflow-core/src/main/java/io/github/agentic/ai/workflow/WorkflowAgent.java)
- [WorkflowDefinitionValidator](https://github.com/agentic-ai-java/argi/blob/f625f6da60c26b280f0df76fbd82285b718e1f7d/argi-orchestration/argi-workflow-core/src/main/java/io/github/agentic/ai/workflow/WorkflowDefinitionValidator.java)
- [WorkflowRegistry](https://github.com/agentic-ai-java/argi/blob/f625f6da60c26b280f0df76fbd82285b718e1f7d/argi-orchestration/argi-workflow-core/src/main/java/io/github/agentic/ai/workflow/WorkflowRegistry.java)
- [Schema contract tests](https://github.com/agentic-ai-java/argi/blob/f625f6da60c26b280f0df76fbd82285b718e1f7d/argi-orchestration/argi-workflow-core/src/test/java/io/github/agentic/ai/workflow/WorkflowSchemaContractTest.java)
- [Subflow boundary tests](https://github.com/agentic-ai-java/argi/blob/f625f6da60c26b280f0df76fbd82285b718e1f7d/argi-orchestration/argi-workflow-core/src/test/java/io/github/agentic/ai/workflow/WorkflowSubflowBoundaryTest.java)
