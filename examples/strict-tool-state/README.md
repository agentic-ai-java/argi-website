# Strict tool state example

Scope: the **Strict tool state** item in
[ARGI #372](https://github.com/agentic-ai-java/argi/issues/372), covering merged
Core PRs [#265](https://github.com/agentic-ai-java/argi/pull/265) and
[#334](https://github.com/agentic-ai-java/argi/pull/334).

## Reproduce

Use JDK 17+ and Maven 3.9.1+. Install the pinned Core commit first:

```bash
# In a separate Core checkout: https://github.com/agentic-ai-java/argi.git
git checkout --detach f625f6da60c26b280f0df76fbd82285b718e1f7d
mvn -B -pl :argi-agent-core -am install -DskipTests -Dcheckstyle.skip -Dspring-javaformat.skip

# In the website checkout
mvn -B -f examples/strict-tool-state/pom.xml compile exec:java
mvn -B -o -f examples/strict-tool-state/pom.xml compile exec:java
```

The source version `2.1.0-RC2-SNAPSHOT` is **not** published to Maven Central.
Reinstall from the commit above before running so the local repository matches
the documented behavior.

## What it checks

- `StateIsolation.readOnlyView`: rejects top-level and nested `List`/`Map`
  mutations, reuses wrapper instances for cyclic containers, and isolates the
  view from later mutations to backing containers.
- `StrictPatchAdmission.admit`: unconditionally discards failed-call patches
  even when `discardPatchOnFailedResult(false)` and `ABORT_RUN` are configured,
  admits conforming patches, and throws `ToolContextPatchViolationException` on
  type violations for successful calls under `ABORT_RUN`.
- `StrictMergeRules.checkUndeclaredConflicts`: reports `UNDECLARED_CONFLICT` for
  multi-writer keys lacking a declared strategy and allows them once declared.
- Standalone `ReActAgent.invoke` with `strictToolState(true)`: rejects nested
  collection mutation, drops a failed call's patch, and keeps the tool failure
  message in the conversation.

## Explicit limitations

- Uses a scripted `ChatClient`; no live provider or credentials are involved.
- Covers `argi-agent-core` directly. Graph-path `AgentToolNode` `KeyStrategy`
  merges and parallel conflict retries are not executed by this example.
