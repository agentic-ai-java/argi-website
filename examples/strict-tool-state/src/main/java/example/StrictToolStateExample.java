package example;

import io.github.agentic.ai.agent.AgentExecutionContext;
import io.github.agentic.ai.agent.AgentOutcome;
import io.github.agentic.ai.agent.AgentRequest;
import io.github.agentic.ai.agent.react.ReActAgent;
import io.github.agentic.ai.agent.react.ToolContextPatchProvider;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchPolicy;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchSpec;
import io.github.agentic.ai.agent.tool.patch.ToolContextPatchViolationException;
import io.github.agentic.ai.agent.tool.patch.strict.StateIsolation;
import io.github.agentic.ai.agent.tool.patch.strict.StrictMergeRules;
import io.github.agentic.ai.agent.tool.patch.strict.StrictPatchAdmission;
import io.github.agentic.ai.agent.tool.patch.strict.ToolUpdateUnit;
import io.github.agentic.ai.api.chat.ChatClient;
import io.github.agentic.ai.api.chat.ChatClientCapabilities;
import io.github.agentic.ai.api.chat.ChatEvent;
import io.github.agentic.ai.api.chat.ChatMessage;
import io.github.agentic.ai.api.chat.ChatRequest;
import io.github.agentic.ai.api.chat.ChatResponse;
import io.github.agentic.ai.api.chat.ChatRole;
import io.github.agentic.ai.api.chat.FinishReason;
import io.github.agentic.ai.api.chat.ToolCall;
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

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Deterministic offline check for strict tool-state contracts against Core
 * {@code f625f6da60c26b280f0df76fbd82285b718e1f7d}. No model or provider is called.
 */
public final class StrictToolStateExample {

	private StrictToolStateExample() {
	}

	public static void main(String[] args) {
		verifyNestedAndCyclicReadIsolation();
		verifyPatchAdmissionRules();
		verifyParallelMergeConflictRule();
		verifyStandaloneReActAgentStrictMode();
		System.out.println("Strict tool state example assertions passed.");
	}

	@SuppressWarnings("unchecked")
	private static void verifyNestedAndCyclicReadIsolation() {
		Map<String, Object> nestedRecord = new HashMap<>(Map.of("approved", false));
		List<Object> records = new ArrayList<>(List.of(nestedRecord));
		List<Object> cycle = new ArrayList<>();
		cycle.add(cycle);

		Map<String, Object> original = new LinkedHashMap<>();
		original.put("records", records);
		original.put("cycle", cycle);

		Map<String, Object> view = StateIsolation.readOnlyView(original);
		requireThrows(UnsupportedOperationException.class, () -> view.put("extra", true), "top-level put");

		List<Map<String, Object>> viewRecords = (List<Map<String, Object>>) view.get("records");
		requireThrows(UnsupportedOperationException.class, () -> viewRecords.get(0).put("approved", true),
				"nested map mutation");

		List<Object> viewCycle = (List<Object>) view.get("cycle");
		require(viewCycle.get(0) == viewCycle, "cyclic container wrapper must reuse the same instance");

		// Later mutation of the caller's backing state must not leak through the outstanding view.
		nestedRecord.put("approved", true);
		require(Boolean.FALSE.equals(viewRecords.get(0).get("approved")),
				"view must be isolated from later backing mutations");
	}

	private static void verifyPatchAdmissionRules() {
		ToolContextPatchPolicy keepOnFailurePolicy = ToolContextPatchPolicy.builder()
			.discardPatchOnFailedResult(false)
			.specFor("counter", ToolContextPatchSpec.builder()
				.writableKey("count")
				.keyType("count", Integer.class)
				.build())
			.onViolation(ToolContextPatchPolicy.ViolationPolicy.ABORT_RUN)
			.build();

		// Hard rule: failed call patches are always discarded, never escalated to ABORT_RUN.
		require(!StrictPatchAdmission.admit(keepOnFailurePolicy, ToolUpdateUnit.failure("counter", Map.of("count", "bad"))),
				"failed call patch must be discarded even when discardPatchOnFailedResult=false");

		require(StrictPatchAdmission.admit(keepOnFailurePolicy, ToolUpdateUnit.success("counter", Map.of("count", 1))),
				"conforming patch must be admitted");

		requireThrows(ToolContextPatchViolationException.class,
				() -> StrictPatchAdmission.admit(keepOnFailurePolicy,
						ToolUpdateUnit.success("counter", Map.of("count", "not-an-int"))),
				"type violation under ABORT_RUN");
	}

	private static void verifyParallelMergeConflictRule() {
		List<Map<String, Object>> patches = List.of(Map.of("shared", "a", "onlyOne", 1), Map.of("shared", "b"));

		var conflict = StrictMergeRules.checkUndeclaredConflicts(patches, Set.of());
		require(conflict.isPresent(), "undeclared multi-writer key must fail");
		require(StrictMergeRules.UNDECLARED_CONFLICT.equals(conflict.get().errorCode()), "error code mismatch");
		require("shared".equals(conflict.get().key()), "offending key mismatch");

		require(StrictMergeRules.checkUndeclaredConflicts(patches, Set.of("shared")).isEmpty(),
				"declared merge strategy key must be accepted");
	}

	@SuppressWarnings("unchecked")
	private static void verifyStandaloneReActAgentStrictMode() {
		AtomicReference<Throwable> rejectedMutation = new AtomicReference<>();
		Tool mutatorAndFail = new ToolWithPatch("mutate_and_fail", ToolResult.error("boom"), Map.of("leak", "leaked")) {
			@Override
			public CompletionStage<ToolResult> execute(ToolCall call, ToolContext context) {
				List<Map<String, Object>> records = (List<Map<String, Object>>) context.attributes().get("records");
				try {
					records.get(0).put("approved", true);
				}
				catch (UnsupportedOperationException ex) {
					rejectedMutation.set(ex);
				}
				return super.execute(call, context);
			}
		};

		ReActAgent agent = ReActAgent.builder(scriptedClient("mutate_and_fail"))
			.tools(new ToolRegistry(List.of(mutatorAndFail)))
			.patchPolicy(ToolContextPatchPolicy.builder().discardPatchOnFailedResult(false).build())
			.strictToolState(true)
			.build();

		Map<String, Object> record = new HashMap<>(Map.of("approved", false));
		AgentRequest request = new AgentRequest(List.of(ChatMessage.user("run tool")),
				Map.of("records", new ArrayList<>(List.of(record))), null);
		AgentOutcome outcome = agent.invoke(request, executionContext()).toCompletableFuture().join();

		require(rejectedMutation.get() instanceof UnsupportedOperationException,
				"ReActAgent strict mode must block nested collection mutation");
		require(!outcome.outputs().containsKey("leak"), "failed call patch must not land in outputs");
		require(outcome.messages().stream().anyMatch(m -> m.role() == ChatRole.TOOL && "boom".equals(m.text())),
				"tool failure message must still reach the conversation");
	}

	private static AgentExecutionContext executionContext() {
		TrustedExecutionContext trusted = TrustedExecutionContext.builder()
			.tenant(new TenantReference("test", "tenant"))
			.principal(new PrincipalReference("test", "principal"))
			.runId("run-strict-example")
			.correlationId("corr-strict-example")
			.budget(ExecutionBudget.unlimited())
			.delegationScope(DelegationScope.none())
			.build();
		return new AgentExecutionContext(trusted, Clock.systemUTC());
	}

	private static ChatClient scriptedClient(String toolName) {
		ToolCall call = new ToolCall("call-1", toolName, "{}");
		Queue<ChatResponse> queue = new ArrayDeque<>(List.of(
				new ChatResponse(null, "test", List.of(ChatMessage.assistant("calling", List.of(call))), List.of(call),
						FinishReason.STOP, new Usage(1L, 1L, 2L), Map.of()),
				new ChatResponse(null, "test", List.of(ChatMessage.assistant("done")), List.of(), FinishReason.STOP,
						new Usage(1L, 1L, 2L), Map.of())));
		return new ChatClient() {
			@Override
			public synchronized CompletionStage<ChatResponse> call(ChatRequest request) {
				return CompletableFuture.completedFuture(queue.remove());
			}

			@Override
			public Flow.Publisher<ChatEvent> stream(ChatRequest request) {
				throw new UnsupportedOperationException();
			}

			@Override
			public ChatClientCapabilities capabilities() {
				return ChatClientCapabilities.basic();
			}
		};
	}

	private static void require(boolean condition, String message) {
		if (!condition) {
			throw new AssertionError(message);
		}
	}

	private static void requireThrows(Class<? extends Throwable> type, Runnable action, String label) {
		try {
			action.run();
		}
		catch (Throwable ex) {
			if (type.isInstance(ex)) {
				return;
			}
			throw new AssertionError(label + ": expected " + type.getSimpleName() + ", got " + ex, ex);
		}
		throw new AssertionError(label + ": expected " + type.getSimpleName() + " to be thrown");
	}

	private static class ToolWithPatch implements Tool, ToolContextPatchProvider {

		private final String name;

		private final ToolResult result;

		private final Map<String, Object> patch;

		ToolWithPatch(String name, ToolResult result, Map<String, Object> patch) {
			this.name = name;
			this.result = result;
			this.patch = patch;
		}

		@Override
		public ToolDefinition definition() {
			return new ToolDefinition(name, name, "{}");
		}

		@Override
		public CompletionStage<ToolResult> execute(ToolCall call, ToolContext context) {
			return CompletableFuture.completedFuture(result);
		}

		@Override
		public Map<String, Object> contextPatch(ToolCall call, ToolResult toolResult) {
			return patch;
		}

	}

}
