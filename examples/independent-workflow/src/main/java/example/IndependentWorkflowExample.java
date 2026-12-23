/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package example;

import io.github.agentic.ai.agent.Agent;
import io.github.agentic.ai.agent.AgentEvent;
import io.github.agentic.ai.agent.AgentExecutionContext;
import io.github.agentic.ai.agent.AgentOutcome;
import io.github.agentic.ai.agent.AgentRequest;
import io.github.agentic.ai.agent.AgentResult;
import io.github.agentic.ai.api.chat.ChatMessage;
import io.github.agentic.ai.api.chat.ToolDefinition;
import io.github.agentic.ai.api.chat.Usage;
import io.github.agentic.ai.api.tool.Tool;
import io.github.agentic.ai.api.tool.ToolContext;
import io.github.agentic.ai.api.tool.ToolRegistry;
import io.github.agentic.ai.api.tool.ToolResult;
import io.github.agentic.ai.runtime.execution.DelegationScope;
import io.github.agentic.ai.runtime.execution.ExecutionBudget;
import io.github.agentic.ai.runtime.execution.PrincipalReference;
import io.github.agentic.ai.runtime.execution.TenantReference;
import io.github.agentic.ai.runtime.execution.TrustedExecutionContext;
import io.github.agentic.ai.workflow.WorkflowAgent;
import io.github.agentic.ai.workflow.WorkflowDefinition;
import io.github.agentic.ai.workflow.WorkflowRegistry;
import io.github.agentic.ai.workflow.WorkflowStep;
import io.github.agentic.ai.workflow.WorkflowSubflowRecursionException;
import io.github.agentic.ai.workflow.WorkflowValidationException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Deterministic checks of merged Core PRs #359 and #360; no model or provider is used. */
public final class IndependentWorkflowExample {

    private static final String INPUT_SCHEMA = """
            {"type":"object","properties":{"question":{"type":"string"}},
            "required":["question"]}""";

    private static final String OUTPUT_SCHEMA = """
            {"type":"object","properties":{"answer":{"type":"object",
            "properties":{"text":{"type":"string"}},"required":["text"]}},
            "required":["answer"]}""";

    public static void main(String[] args) throws Exception {
        publishRejectsInvalidSchemaDocuments();
        inputViolationRunsNoTools();
        validRunAndOutputViolation();
        repeatedSuspensionKeepsRemainingSteps();
        resumeDoesNotRevalidateInputsButChecksOutputs();
        resumeRejectsMismatchedIdentityAndConsumesToken();
        publishRejectsResolvableCycles();
        configuredDepthRejectsAcyclicChains();
        subflowInputSchemaIsNotAParentRunGate();
        System.out.println("PASS: schema publish/input/output boundaries, repeated resume and identity,"
                + " subflow cycles/depth and shared parent inputs");
    }

    static void publishRejectsInvalidSchemaDocuments() {
        for (String schema : List.of("{\"required\":\"question\"}", "[]", "123", "{\"type\":" )) {
            expectThrows(IllegalArgumentException.class, () -> new WorkflowRegistry().publish(toolDefinition(schema, null)),
                    "inputSchema");
            expectThrows(IllegalArgumentException.class, () -> WorkflowAgent.builder(toolDefinition(null, schema)).build(),
                    "outputSchema");
        }
        new WorkflowRegistry().publish(toolDefinition("{}", "true"));
    }

    static void inputViolationRunsNoTools() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        WorkflowAgent workflow = WorkflowAgent.builder(toolDefinition(INPUT_SCHEMA, null))
                .tools(new ToolRegistry(List.of(recordingTool(executions)))).build();
        WorkflowValidationException failure = expectFailure(WorkflowValidationException.class,
                () -> invoke(workflow, new AgentRequest(List.of(ChatMessage.user("hello")), Map.of(), null)));
        check(failure.issues().stream().anyMatch(issue ->
                AgentResult.ERROR_CODE_SCHEMA_VIOLATION.equals(issue.errorCode())), "missing structured issue");
        check(executions.get() == 0, "input rejection must precede every tool side effect");
    }

    static void validRunAndOutputViolation() throws Exception {
        WorkflowDefinition definition = agentDefinition(INPUT_SCHEMA, OUTPUT_SCHEMA);
        WorkflowAgent valid = WorkflowAgent.builder(definition)
                .agents(Map.of("reviewer", completedAgent("approved"))).build();
        AgentOutcome outcome = invoke(valid, request("question"));
        check(outcome.status() == AgentOutcome.Status.COMPLETED, "valid workflow did not complete");
        check(answerText(outcome).equals("approved"), "agent output was not stored under answer");

        WorkflowAgent invalid = WorkflowAgent.builder(definition)
                .agents(Map.of("reviewer", completedAgent(42))).build();
        WorkflowValidationException failure = expectFailure(WorkflowValidationException.class,
                () -> invoke(invalid, request("question")));
        check(failure.issues().stream().anyMatch(issue ->
                issue.fieldPath().contains("answer") && issue.fieldPath().contains("text")),
                "output issue must identify the violating field");
    }

    static void repeatedSuspensionKeepsRemainingSteps() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger followingSteps = new AtomicInteger();
        Agent child = agent(request -> {
            int call = calls.incrementAndGet();
            if (call <= 2) {
                return new AgentOutcome(AgentOutcome.Status.SUSPENDED, List.of(), Map.of(), new Usage(0L, 0L, 0L),
                        new AgentOutcome.Suspension("child-token-" + call, Map.of("confirmation", call)));
            }
            return completed("approved");
        });
        WorkflowDefinition definition = new WorkflowDefinition("review", "1",
                List.of(new WorkflowStep.Agent("answer", "reviewer"),
                        new WorkflowStep.Tool("record", "record", Map.of())), INPUT_SCHEMA, OUTPUT_SCHEMA, Map.of());
        WorkflowAgent workflow = WorkflowAgent.builder(definition).agents(Map.of("reviewer", child))
                .tools(new ToolRegistry(List.of(recordingTool(followingSteps)))).build();

        AgentOutcome first = invoke(workflow, request("question"));
        check(first.status() == AgentOutcome.Status.SUSPENDED, "first suspension missing");
        AgentOutcome second = invoke(workflow, resume(first));
        check(second.status() == AgentOutcome.Status.SUSPENDED, "second suspension missing");
        check(!first.suspension().resumeToken().equals(second.suspension().resumeToken()),
                "each suspension must issue a fresh workflow token");
        AgentOutcome completed = invoke(workflow, resume(second));
        check(completed.status() == AgentOutcome.Status.COMPLETED, "workflow did not finish after two resumes");
        check(calls.get() == 3, "each resume must invoke the child exactly once");
        check(followingSteps.get() == 1, "the step after the resumed child must still execute");
        check(answerText(completed).equals("approved"), "resumed output missing");
    }

    static void resumeDoesNotRevalidateInputsButChecksOutputs() throws Exception {
        WorkflowAgent valid = WorkflowAgent.builder(agentDefinition(INPUT_SCHEMA, OUTPUT_SCHEMA))
                .agents(Map.of("reviewer", suspendingThenCompleting("approved"))).build();
        AgentOutcome validSuspension = invoke(valid, request("question"));
        AgentOutcome resumed = invoke(valid, resume(validSuspension));
        check(resumed.status() == AgentOutcome.Status.COMPLETED,
                "empty resume inputs must not be checked against the fresh-run input schema");

        WorkflowAgent workflow = WorkflowAgent.builder(agentDefinition(INPUT_SCHEMA, OUTPUT_SCHEMA))
                .agents(Map.of("reviewer", suspendingThenCompleting(42))).build();
        AgentOutcome suspended = invoke(workflow, request("question"));
        // No inputs are supplied on resume. Output validation still applies.
        WorkflowValidationException failure = expectFailure(WorkflowValidationException.class,
                () -> invoke(workflow, resume(suspended)));
        check(!failure.issues().isEmpty(), "resume output violation was not reported");
    }

    static void resumeRejectsMismatchedIdentityAndConsumesToken() throws Exception {
        WorkflowAgent workflow = WorkflowAgent.builder(agentDefinition(INPUT_SCHEMA, OUTPUT_SCHEMA))
                .agents(Map.of("reviewer", suspendingThenCompleting("approved"))).build();
        AgentOutcome suspended = invoke(workflow, request("question"));
        AgentRequest resume = resume(suspended);
        IllegalArgumentException mismatch = expectFailure(IllegalArgumentException.class,
                () -> invoke(workflow, resume, context("different-workflow-run")));
        check(mismatch.getMessage().contains("Unknown or unauthorized workflow resume token"),
                "identity mismatch must reject the resume: " + mismatch.getMessage());
        expectFailure(IllegalArgumentException.class, () -> invoke(workflow, resume));
    }

    static void publishRejectsResolvableCycles() {
        WorkflowRegistry selfRegistry = new WorkflowRegistry();
        expectThrows(IllegalArgumentException.class, () -> selfRegistry.publish(new WorkflowDefinition("self", "1",
                List.of(new WorkflowStep.Subflow("again", "self", "1")))), "self@1 -> self@1");

        WorkflowRegistry registry = new WorkflowRegistry();
        // A forward reference is allowed when the target is not published yet.
        registry.publish(new WorkflowDefinition("second", "1",
                List.of(new WorkflowStep.Subflow("back", "first", "1"))));
        expectThrows(IllegalArgumentException.class, () -> registry.publish(new WorkflowDefinition("first", "1",
                List.of(new WorkflowStep.Subflow("next", "second", "1")))), "first@1 -> second@1 -> first@1");
    }

    static void configuredDepthRejectsAcyclicChains() throws Exception {
        WorkflowRegistry registry = new WorkflowRegistry();
        registry.publish(new WorkflowDefinition("leaf", "1",
                List.of(new WorkflowStep.Tool("work", "record", Map.of()))));
        registry.publish(new WorkflowDefinition("inner", "1", List.of(new WorkflowStep.Subflow("next", "leaf", "1"))));
        registry.publish(new WorkflowDefinition("middle", "1", List.of(new WorkflowStep.Subflow("next", "inner", "1"))));
        WorkflowDefinition root = new WorkflowDefinition("root", "1",
                List.of(new WorkflowStep.Subflow("next", "middle", "1")));
        registry.publish(root);
        WorkflowAgent workflow = WorkflowAgent.builder(root).registry(registry).subflowMaxDepth(2)
                .tools(new ToolRegistry(List.of(recordingTool(new AtomicInteger())))).build();
        WorkflowSubflowRecursionException failure = expectFailure(WorkflowSubflowRecursionException.class,
                () -> invoke(workflow, request("question")));
        check(failure.chain().equals(List.of("root@1", "middle@1", "inner@1", "leaf@1")),
                "depth failure must identify the complete chain: " + failure.chain());
    }

    static void subflowInputSchemaIsNotAParentRunGate() throws Exception {
        WorkflowRegistry registry = new WorkflowRegistry();
        registry.publish(toolDefinition(INPUT_SCHEMA, null));
        WorkflowDefinition parent = new WorkflowDefinition("parent", "1",
                List.of(new WorkflowStep.Subflow("call", "tools", "1")));
        registry.publish(parent);
        AtomicInteger executions = new AtomicInteger();
        WorkflowAgent workflow = WorkflowAgent.builder(parent).registry(registry)
                .tools(new ToolRegistry(List.of(recordingTool(executions)))).build();
        AgentOutcome outcome = invoke(workflow, new AgentRequest(List.of(ChatMessage.user("hello")), Map.of(), null));
        check(outcome.status() == AgentOutcome.Status.COMPLETED, "valid parent run failed");
        check(executions.get() == 1, "subflow must share the parent run without re-gating its inputs");
    }

    static WorkflowDefinition toolDefinition(String inputSchema, String outputSchema) {
        return new WorkflowDefinition("tools", "1", List.of(new WorkflowStep.Tool("work", "record", Map.of())),
                inputSchema, outputSchema, Map.of());
    }

    static WorkflowDefinition agentDefinition(String inputSchema, String outputSchema) {
        return new WorkflowDefinition("agent", "1", List.of(new WorkflowStep.Agent("answer", "reviewer")),
                inputSchema, outputSchema, Map.of());
    }

    static AgentRequest request(String question) {
        return new AgentRequest(List.of(ChatMessage.user("review")), Map.of("question", question), null);
    }

    static AgentRequest resume(AgentOutcome suspended) {
        return new AgentRequest(List.of(), Map.of(), suspended.suspension().resumeToken());
    }

    static AgentOutcome invoke(WorkflowAgent workflow, AgentRequest request) throws Exception {
        return invoke(workflow, request, context());
    }

    static AgentOutcome invoke(WorkflowAgent workflow, AgentRequest request, AgentExecutionContext context)
            throws Exception {
        try (context) {
            return workflow.invoke(request, context).get(5, TimeUnit.SECONDS);
        }
    }

    static AgentExecutionContext context() {
        // Fresh and resumed invocations must use the same trusted run identity.
        return context("same-workflow-run");
    }

    static AgentExecutionContext context(String runId) {
        TrustedExecutionContext trusted = TrustedExecutionContext.builder()
                .tenant(new TenantReference("example", "tenant"))
                .principal(new PrincipalReference("example", "user"))
                .runId(runId).correlationId("example")
                .budget(ExecutionBudget.unlimited()).delegationScope(DelegationScope.none()).build();
        return new AgentExecutionContext(trusted, Clock.systemUTC());
    }

    static Agent completedAgent(Object text) {
        return agent(request -> completed(text));
    }

    static Agent suspendingThenCompleting(Object text) {
        return agent(request -> request.resumeToken() == null
                ? new AgentOutcome(AgentOutcome.Status.SUSPENDED, List.of(), Map.of(), new Usage(0L, 0L, 0L),
                        new AgentOutcome.Suspension("child-token", Map.of("confirmation", "required")))
                : completed(text));
    }

    static AgentOutcome completed(Object text) {
        return AgentOutcome.completed(List.of(ChatMessage.assistant("done")), Map.of("text", text),
                new Usage(0L, 0L, 0L));
    }

    static Agent agent(Function<AgentRequest, AgentOutcome> function) {
        return (request, context) -> subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
            private boolean started;
            public void request(long demand) {
                if (demand > 0 && !started) {
                    started = true;
                    subscriber.onNext(new AgentEvent.Finished(function.apply(request)));
                    subscriber.onComplete();
                }
            }
            public void cancel() { }
        });
    }

    static Tool recordingTool(AtomicInteger executions) {
        return new Tool() {
            public ToolDefinition definition() {
                return new ToolDefinition("record", "record", "{}");
            }
            public CompletionStage<ToolResult> execute(io.github.agentic.ai.api.chat.ToolCall call, ToolContext context) {
                executions.incrementAndGet();
                return CompletableFuture.completedFuture(ToolResult.text("recorded"));
            }
        };
    }

    static String answerText(AgentOutcome outcome) {
        Object answer = outcome.outputs().get("answer");
        check(answer instanceof Map<?, ?>, "answer is not an output map");
        return (String) ((Map<?, ?>) answer).get("text");
    }

    static <T extends Throwable> T expectFailure(Class<T> type, ThrowingInvocation invocation) throws Exception {
        try {
            invocation.run();
            throw new AssertionError("expected " + type.getSimpleName());
        }
        catch (ExecutionException error) {
            check(type.isInstance(error.getCause()), "unexpected cause: " + error.getCause());
            return type.cast(error.getCause());
        }
    }

    static void expectThrows(Class<? extends Throwable> type, Runnable invocation, String messagePart) {
        try {
            invocation.run();
            throw new AssertionError("expected " + type.getSimpleName());
        }
        catch (Throwable error) {
            check(type.isInstance(error), "unexpected failure: " + error);
            check(error.getMessage() != null && error.getMessage().contains(messagePart),
                    "unexpected failure message: " + error.getMessage());
        }
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    interface ThrowingInvocation {
        void run() throws Exception;
    }

}
