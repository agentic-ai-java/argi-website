package example;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Map;

import io.github.agentic.ai.workflow.graph.StateGraph;
import io.github.agentic.ai.workflow.graph.action.AsyncNodeAction;
import io.github.agentic.ai.workflow.graph.scheduling.ScheduleConfig;
import io.github.agentic.ai.workflow.graph.scheduling.ScheduledAgentManager;
import io.github.agentic.ai.workflow.graph.scheduling.ScheduledAgentManagerFactory;
import io.github.agentic.ai.workflow.graph.scheduling.ScheduledAgentTask;

/** Run in its own JVM: shutting down the default manager is permanent. */
public final class SchedulingRegistration {
    public static void main(String[] args) throws Exception {
        var graph = new StateGraph("registration-example", Map::of)
                .addNode("noop", AsyncNodeAction.node_async(state -> Map.of()))
                .addEdge(StateGraph.START, "noop")
                .addEdge("noop", StateGraph.END)
                .compile();
        var config = ScheduleConfig.builder().initialDelay(Duration.ofDays(1).toMillis()).build();
        var factory = ScheduledAgentManagerFactory.getInstance();
        var owner = factory.getManager();
        // A sentinel, not a second scheduler: stopping the old task must not call it.
        var replacement = (ScheduledAgentManager) Proxy.newProxyInstance(
                ScheduledAgentManager.class.getClassLoader(), new Class<?>[]{ScheduledAgentManager.class},
                (proxy, method, arguments) -> { throw new AssertionError("Unexpected call: " + method); });
        try {
            var task = new ScheduledAgentTask(graph, config);
            check(owner.getTask(task.getTaskId()).orElseThrow() == task, "not registered before start");
            task.start();
            factory.registerProvider(() -> replacement);
            task.stop();
            task.stop();
            check(task.isStopped() && owner.getTask(task.getTaskId()).isEmpty(), "task was not released");
        } finally {
            factory.registerProvider(() -> owner);
            owner.shutdown();
        }
        try {
            new ScheduledAgentTask(graph, config);
            throw new AssertionError("registered after shutdown");
        } catch (IllegalStateException expected) {
            check(owner.isShutdown() && owner.getActiveTaskCount() == 0, "registration leaked");
        }
        System.out.println("PASS: registration ownership, repeated stop, shutdown rejection");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
