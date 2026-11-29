---
title: Scheduled graph tasks
sidebar_label: Scheduling
description: Register, start and stop a scheduled graph with its owning manager.
---

# Scheduled graph tasks

This guide uses `io.github.agentic-ai-java:argi-workflow-graph-core:2.1.0-RC2-SNAPSHOT` from
[Core 37508d1](https://github.com/agentic-ai-java/argi/tree/37508d1c6aec6d47e839074136a1b44da376c7c2).
This is a source baseline, not a claim about availability on Maven Central.

## Create and start a task

Given a compiled graph, choose a schedule with `ScheduleConfig`. The builder checks cron,
fixed delay, fixed rate, initial delay (one-time), then a custom Spring trigger, in that order.
Fixed delay and fixed rate accept milliseconds. A listener can observe task start/stop and
individual execution start, completion or failure by overriding `ScheduleLifecycleListener.onEvent`.

```java
import io.github.agentic.ai.workflow.graph.scheduling.ScheduleConfig;
import io.github.agentic.ai.workflow.graph.scheduling.ScheduledAgentManagerFactory;
import io.github.agentic.ai.workflow.graph.scheduling.ScheduledAgentTask;

var config = ScheduleConfig.builder().fixedDelay(60_000).initialDelay(5_000).build();
var owner = ScheduledAgentManagerFactory.getInstance().getManager();
var task = new ScheduledAgentTask(compiledGraph, config);
// In this example no other thread switches providers during construction.
// The owner can already look up task.getTaskId(), before the first execution.
task.start();
```

## Stop a task or shut down the manager?

Construction registers the task with the manager selected at that moment; `start()` schedules it.
Switching the factory provider affects future tasks, not existing ones. Keep the task reference:
`task.stop()` cancels scheduled execution and unregisters from the **original owner**, even if
the factory now points elsewhere. Calling it again does not unregister twice. Looking up the old
ID on the replacement manager is not a substitute.

Use `stop()` for one task. The default manager's `shutdown()` stops registered tasks,
clears its registry and shuts down its scheduler. Registration and shutdown are mutually
exclusive: a registration admitted first is cleaned up by shutdown; one that reaches the
registration lock after shutdown is rejected with `IllegalStateException`. Do not shut down
the process-wide default manager just to remove one task.

The [standalone example](https://github.com/agentic-ai-java/argi-website/tree/main/examples/scheduling-registration)
checks registration before start, repeated stop after switching providers and rejection after
shutdown in its own JVM. It requires neither a model nor a timer delay, and does not simulate
distributed scheduling.
