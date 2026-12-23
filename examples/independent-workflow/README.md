# Independent workflow example

Scope: only merged Core PRs [#359](https://github.com/agentic-ai-java/argi/pull/359) and
[#360](https://github.com/agentic-ai-java/argi/pull/360), for the Independent Workflow item in
[ARGI #372](https://github.com/agentic-ai-java/argi/issues/372). The Chinese and English
`independent-workflow` guides describe the contract. Following Core's `WorkflowCoreTest`, this fixture
drives the real `WorkflowRegistry` and `WorkflowAgent` with application-supplied `Agent` and `Tool`
implementations. It is deterministic, not a provider adapter or durable workflow service.

## Reproduce

Use JDK 17+ and Maven 3.9.1+. Install the pinned Core commit first:

```bash
# In a Core checkout: https://github.com/agentic-ai-java/argi.git
git checkout --detach f625f6da60c26b280f0df76fbd82285b718e1f7d
mvn -B -pl :argi-workflow-core -am install -DskipTests -Dcheckstyle.skip -Dspring-javaformat.skip

# In the website checkout
mvn -B -f examples/independent-workflow/pom.xml compile exec:java
mvn -B -o -f examples/independent-workflow/pom.xml compile exec:java
```

The POM depends on `argi-workflow-core` version `2.1.0-RC2-SNAPSHOT`. That source version does
**not** prove Maven Central publication or identify artifact contents. Install the exact SHA above
into the local Maven repository first; a pre-existing artifact with the same version could be
different source. `argi-workflow-core` supplies `WorkflowAgent` and the workflow DSL; the `Agent`,
`Tool`, message and runtime-context contracts arrive transitively through `argi-agent-api`,
`argi-api` and `argi-runtime-api`. The first example command resolves plugins/dependencies. After
it succeeds, `-o` uses the local cache; the Java fixture itself performs no provider or network calls.

To force recompilation offline, remove only this example's `target` directory before repeating
the second command. An uncached `clean` plugin would itself require online resolution.

## Assertions

- Invalid JSON, invalid meta-schema values, arrays and scalar schemas are rejected at publish/build;
  object and boolean schemas remain valid.
- A missing required input raises structured `WorkflowValidationException` issues with zero tool
  executions. Valid input/output completes; an invalid output field fails instead of completing.
- Two consecutive child suspensions produce fresh workflow tokens. Each resume invokes the child
  exactly once, retains the final output, and still runs the following tool step.
- A valid resume with empty inputs completes without fresh-run input revalidation; a separate
  invalid-output resume still fails. A child input schema is not reapplied as a gate when its
  definition runs as a subflow sharing parent inputs.
- A resume with a different trusted run identity is rejected; retrying that token with the original
  identity also fails because the first attempt consumed it.
- Direct and resolvable indirect cycles fail at publish; a forward reference can publish first.
  An acyclic root/middle/inner/leaf chain exceeds a configured depth of two with a structured
  `WorkflowSubflowRecursionException.chain()` rather than stack exhaustion.

No model, credentials, Spring, Reactor, Graph, Extensions artifact, external tool or provider
service is used. The scripted Agent only exercises workflow composition and outcome boundaries.
Failed assertions fail the Maven command without requiring Java `-ea`.

## Validation record

Validated on 2026-12-22 on Windows 11 amd64 with Temurin JDK 17.0.20.1, Maven 3.9.16, Node
24.20.0 and npm 11.19.0; Java release target is 17. Website base:
`7d2c2b17ed58ec5a411bf2923dbaea9e48f067e0`. Core base:
`f625f6da60c26b280f0df76fbd82285b718e1f7d`.

- Core targeted tests command:

  ```bash
  mvn -B -pl :argi-workflow-core test -Dtest=WorkflowSchemaContractTest,WorkflowSubflowBoundaryTest
  ```

  The module-only run passed: 27 tests, zero failures/errors/skips. An initial reactor-wide
  attempt was invalidated by running two Maven builds concurrently in the same Core checkout;
  this is not reported as a source/test failure. This is a targeted run, not a full Core suite
  claim. No Core source was edited.
- Example execution passed with online dependency resolution and Maven `-o` as shown above.
  Offline recompilation and execution also passed with
  `mvn -B -o -f examples/independent-workflow/pom.xml clean compile exec:java`.
  The only runtime logging notice is the expected SLF4J no-provider warning.
- Website checks are `npm run typecheck`, `npm run lint`, `npm run verify:contract`, `npm run build`,
  and `git diff --check`; all passed. Markdownlint 0.20.0 passed for both guides and this README with:

  ```bash
  npx --yes --package markdownlint-cli2@0.20.0 markdownlint-cli2 docs/frameworks/agent-framework/independent-workflow.md i18n/en/docusaurus-plugin-content-docs/current/frameworks/agent-framework/independent-workflow.md examples/independent-workflow/README.md
  ```

  The build covers `zh-Hans` and `en` plus Pagefind indexing. Existing non-fatal warnings concern
  outdated Browserslist data and Pagefind's lack of Chinese stemming. The existing contract checker
  contains older API literal checks; its success is not Java compatibility evidence. The compiled
  fixture supplies that evidence.

## Explicit limitations

No live model, network cancellation, durable checkpoint/restart, token expiry, exactly-once side
effects, suspension in parallel branches, loop DSL, default depth-16 integration run, or Graph-backed
agent is claimed. Default depth, legal parallel/sequential subflow reuse and loop continuation are
checked by the cited Core tests; this executable focuses on the configured-depth, shared-input and
identity boundaries. Other ARGI #372 capabilities and site-wide onboarding migration remain outside
this contribution.
