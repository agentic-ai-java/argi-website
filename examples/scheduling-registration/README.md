# Scheduling registration lifecycle

Use Java 17+ and Maven 3.9.1+. In a separate Core checkout, install the exact source revision first:

```sh
git checkout --detach 37508d1c6aec6d47e839074136a1b44da376c7c2
mvn -B -pl :argi-workflow-graph-core -am install -DskipTests -Dcheckstyle.skip -Dspring-javaformat.skip
```

Then run from the website root:

```sh
mvn -B -f examples/scheduling-registration/pom.xml compile exec:java
# Once dependencies and plugins are cached:
mvn -B -o -f examples/scheduling-registration/pom.xml compile exec:java
```

Expected: `PASS: registration ownership, repeated stop, shutdown rejection`.
The snapshot coordinate alone does not pin source or imply Maven Central publication.
Use a standalone Maven process: the example shuts down the default JVM singleton.
It uses a real task and default manager, with a sentinel replacement provider to detect
a call to the wrong owner. It does not wait for a timer, invoke a model, or simulate
a concurrent shutdown. For the controlled concurrent interleaving see
[ScheduledAgentManagerShutdownMutexTest](https://github.com/agentic-ai-java/argi/blob/37508d1c6aec6d47e839074136a1b44da376c7c2/argi-orchestration/argi-workflow-graph-core/src/test/java/io/github/agentic/ai/workflow/graph/scheduling/ScheduledAgentManagerShutdownMutexTest.java).
