---
title: 定时调度
sidebar_label: 定时调度
description: 使用 Graph Core 的 ScheduledAgentTask、ScheduleConfig 和 ScheduledAgentManager 管理定时图执行。
keywords: [Graph, Scheduling, ScheduleConfig, ScheduledAgentTask, ScheduledAgentManager, 定时任务]
---

# 定时调度

Graph Core 提供了本地定时执行图的基础类。`ScheduleConfig` 描述调度策略，`ScheduledAgentTask` 绑定 `CompiledGraph` 和调度配置，`ScheduledAgentManager` 管理已注册任务。

本文对应 [Core 37508d1](https://github.com/agentic-ai-java/argi/tree/37508d1c6aec6d47e839074136a1b44da376c7c2) 的
`io.github.agentic-ai-java:argi-workflow-graph-core:2.1.0-RC2-SNAPSHOT`，不代表该版本已发布到 Maven Central。

## 核心类型

| 类型 | 说明 |
| --- | --- |
| `ScheduleConfig` | 定义调度模式、输入、运行配置、重试和生命周期监听器。 |
| `ScheduledAgentTask` | 负责按调度策略执行 `CompiledGraph`。创建时会注册到全局 `ScheduledAgentManager`。 |
| `ScheduledAgentManager` | 管理任务注册、注销、查询、活动任务统计和关闭。 |
| `DefaultScheduledAgentManager` | 默认本地实现。 |
| `ScheduledAgentManagerFactory` | 获取全局 manager 实例。 |
| `ScheduleLifecycleListener` | 监听调度开始、停止、执行开始、执行完成和执行失败。 |

## 调度模式

`ScheduleConfig.ScheduleMode` 当前包含以下模式：

| 模式 | 配置入口 | 说明 |
| --- | --- | --- |
| `CRON` | `cronExpression(String)` | 使用 cron 表达式触发。 |
| `FIXED_DELAY` | `fixedDelay(long)` | 上一次执行完成后延迟指定毫秒再执行。 |
| `FIXED_RATE` | `fixedRate(long)` | 按固定频率执行。 |
| `ONE_TIME` | `initialDelay(long)` | 延迟指定毫秒后执行一次。 |
| `TRIGGER` | `trigger(Trigger)` | 使用 Spring `Trigger` 自定义触发逻辑。 |

`ScheduleConfig` 根据设置的字段推断模式：cron 优先，其次是 fixed delay、fixed rate、initial delay 和 trigger。

## 创建定时任务

```java
import io.github.agentic.ai.workflow.graph.RunnableConfig;
import io.github.agentic.ai.workflow.graph.scheduling.ScheduleConfig;
import io.github.agentic.ai.workflow.graph.scheduling.ScheduledAgentTask;

import java.time.Duration;
import java.util.Map;

ScheduleConfig config = ScheduleConfig.builder()
    .cronExpression("0 */5 * * * *")
    .inputs(Map.of("input", "Run scheduled analysis"))
    .runnableConfig(RunnableConfig.builder()
        .threadId("scheduled-analysis")
        .build())
    .maxRetries(2)
    .retryDelay(Duration.ofSeconds(10))
    .build();

ScheduledAgentTask task = new ScheduledAgentTask(compiledGraph, config).start();
```

## 生命周期监听

`ScheduleLifecycleListener.ScheduleEvent` 当前包含：

| 事件 | 说明 |
| --- | --- |
| `STARTED` | 调度任务已启动。 |
| `STOPPED` | 调度任务已停止。 |
| `EXECUTION_STARTED` | 单次图执行开始。 |
| `EXECUTION_COMPLETED` | 单次图执行完成，回调数据为结果状态。 |
| `EXECUTION_FAILED` | 单次图执行失败，回调数据为异常。 |

```java
ScheduleConfig config = ScheduleConfig.builder()
    .fixedRate(60_000)
    .initialDelay(5_000)
    .inputs(Map.of("input", "Collect metrics"))
    .addListener(new io.github.agentic.ai.workflow.graph.scheduling.ScheduleLifecycleListener() {
        @Override
        public void onEvent(ScheduleEvent event, Object data) {
            System.out.println("Schedule event: " + event);
        }
    })
    .build();
```

## 管理任务

```java
import io.github.agentic.ai.workflow.graph.scheduling.ScheduledAgentManager;
import io.github.agentic.ai.workflow.graph.scheduling.ScheduledAgentManagerFactory;

ScheduledAgentManager manager = ScheduledAgentManagerFactory.getInstance().getManager();

String taskId = task.getTaskId();
int activeCount = manager.getActiveTaskCount();

manager.getTask(taskId).ifPresent(ScheduledAgentTask::stop);
```

**注册不是启动。** 构造任务时就会向工厂当前选中的 manager 注册；即使还没调用 `start()`，该 manager 也能按 ID 找到任务。
切换 provider 只影响之后构造的任务，不迁移旧任务。保留原任务引用：调用 `task.stop()` 会取消已安排的执行并向**原注册 manager** 注销，重复停止不会再次注销。不要从新 manager 按旧 ID 查找任务。

**关闭与注册互斥。** 默认 manager 的 `shutdown()` 停止已注册的任务、清空登记并关闭调度器。
若注册先完成，关闭流程会清理它；若关闭先取得写锁，随后构造任务会抛出 `IllegalStateException`，不会遗留登记。
只想停止一个任务时用 `stop()`，不要关闭进程共享的默认 manager。

[可运行的 Java 示例](https://github.com/agentic-ai-java/argi-website/tree/main/examples/scheduling-registration)在独立 JVM 中验证构造即注册、切换 provider 后重复停止、关闭后拒绝注册。它不验证分布式调度，也不依赖模型或计时等待。

