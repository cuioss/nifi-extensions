# Agent Instructions — NiFi Extensions

## Project

Custom Apache NiFi processors for JWT authentication and validation with a web-based configuration UI.

### Modules (9 reactor modules)
- **nifi-cuioss-api** (JAR) — Service-API interfaces (`JwtIssuerConfigService`) and JWT attribute contracts
- **nifi-cuioss-api-nar** (NAR) — Service-API NAR exposing the api interfaces to other NARs (sits over `standard-services-api-nar`)
- **nifi-cuioss-common** (JAR) — Shared implementation: configuration manager, issuer parsing, i18n
- **nifi-cuioss-processors** (JAR) — `MultiIssuerJWTTokenAuthenticator` (FlowFile-based JWT validation)
- **nifi-cuioss-rest-processors** (JAR) — `RestApiGateway` processor (HTTP gateway with JWT auth, RFC 9457 error responses)
- **nifi-cuioss-ui** (WAR) — Web UI for processor configuration (Java servlets + JavaScript)
- **nifi-cuioss-nar** (NAR) — NiFi Archive bundling common + processors + rest-processors + the UI WAR (sits over `nifi-cuioss-api-nar`)
- **integration-testing** (JAR) — Docker-based integration tests (NiFi + Keycloak)
- **e-2-e-playwright** (Node.js) — Playwright E2E and WCAG accessibility tests

Deployment requires **two** NARs: `nifi-cuioss-nar` and `nifi-cuioss-api-nar`.

## Build Commands

**Never hard-code build tool commands** (`./mvnw`, `npm run`, …). Invoke builds via the canonical plan-marshall executor commands below so module/profile resolution stays correct. Always use a 10-minute Bash timeout (`600000` ms) for build commands, and analyze each build's TOON result (`status`, `errors[N]{file,line,message,category}`, `log_file`) rather than scanning raw stdout.

- **Compile:** `python3 .plan/execute-script.py plan-marshall:build-maven:maven run --command-args "compile"`
- **Quality gate:** `python3 .plan/execute-script.py plan-marshall:build-maven:maven run --command-args "verify -Psonar"`
- **Full verify:** `python3 .plan/execute-script.py plan-marshall:build-maven:maven run --command-args "verify"`
- **Integration tests:** `python3 .plan/execute-script.py plan-marshall:build-maven:maven run --command-args "verify -Pintegration-tests -pl integration-testing -am"` — `-am` adds only the root POM to the reactor; the two NAR files come from the nested build in `copy-deployment.sh`. The runbook (container lifecycle, concurrency rule) lives in the `/deploy it` skill mode
- **Coverage:** `python3 .plan/execute-script.py plan-marshall:build-maven:maven run --command-args "verify -Pcoverage"`
- **Module tests (e-2-e-playwright-npm):** `python3 .plan/execute-script.py plan-marshall:build-npm:npm run --command-args "run test --prefix=e-2-e-playwright"` — only on e-2-e-playwright-npm
- **Module tests (nifi-cuioss-ui-npm):** `python3 .plan/execute-script.py plan-marshall:build-npm:npm run --command-args "run test --prefix=nifi-cuioss-ui"` — only on nifi-cuioss-ui-npm

## Docker E2E Deployment

Use `/deploy` skill for full runbook. Quick reference:

- **First start:** `./integration-testing/src/main/docker/run-and-deploy.sh`
- **Redeploy after code changes:** `./integration-testing/src/main/docker/redeploy-nifi.sh` — keeps the NiFi image; after changes to the `Dockerfile`, `nifi/conf/` (settings, flow) or the certificate use the first-start script
- **Stop containers:** `cd integration-testing/src/main/docker && docker compose down -v`
- **Run E2E tests (containers running):** `cd e-2-e-playwright && npm run playwright:test`

**Gotchas** (full diagnosis in `/deploy troubleshoot`): after any (re)deploy confirm NiFi actually *started* — container health plus no `Encountered duplicate UI` crash from stale-version NARs that `down -v` won't clear; and when a plan worktree is active, run the *worktree's* deploy script (not main's) or you ship stale `main` code.

### Running Maven integration tests (`-Pintegration-tests`)

To run the integration-testing module's Java Failsafe ITs, use the `/deploy it` skill mode — the runbook (self-managed container lifecycle, the `-pl integration-testing -am` invocation, and the concurrency rule) lives there. The reactor of that invocation holds only the root POM and `integration-testing`; `deploy-and-start.sh` gets the two NAR files from the nested build in `copy-deployment.sh`, which runs whenever one of them is missing.

## Conventions

The detailed language/testing standards live in plan-marshall skills — load them on demand instead of duplicating here. Each bullet names the skill that owns the standard (Java 21 features, Lombok, CuiLogger, JUnit/AAA/coverage, CUI test libraries, JS modules/lint, Jest):

- **Java core** (Java 21 records, switch expressions, text blocks, pattern matching, sealed classes) — `pm-dev-java:java-core`
- **Lombok** (@Builder, @Value, @NonNull, @UtilityClass) — `pm-dev-java:java-lombok`
- **Null safety** (no null returns — use Optional or empty collections) — `pm-dev-java:java-null-safety`
- **CUI logging** (CuiLogger, `LOGGER` constant, `%s` substitutions, LogRecord; no log4j/slf4j/System.out) — `pm-dev-java-cui:cui-logging`
- **JUnit / coverage** (AAA pattern, `@DisplayName`, `@Nested`, parameterized for 3+ variants, 80% Java line coverage) — `pm-dev-java:junit-core`
- **CUI test libraries** (cui-test-generator, cui-test-value-objects, cui-test-juli-logger; no Mockito/PowerMock) — `pm-dev-java-cui:cui-testing`
- **JavaScript core** (ES modules, `const` over `let`, no `var`) — `pm-dev-frontend:javascript`
- **JS lint/format** (ESLint + Prettier) — `pm-dev-frontend:lint-config`
- **JS unit tests** (Jest; 80% lines, 75% branches, 78% functions) — `pm-dev-frontend:jest-testing`

Project-specific conventions (not covered by the skills above):

- **AsciiDoc** (.adoc) for documentation

## Forbidden Practices

Language-level prohibitions are owned by the skills referenced under [Conventions](#conventions) (no Mockito/PowerMock → `pm-dev-java-cui:cui-testing`; no log4j/slf4j/System.out → `pm-dev-java-cui:cui-logging`; no `var` → `pm-dev-frontend:javascript`; no null returns → `pm-dev-java:java-null-safety`). Project-specific prohibitions:

- **No direct Hamcrest** — OK as REST Assured transitive dependency; do not use standalone
- **EasyMock is an approved exception** to the no-mocking-framework rule (which bans Mockito/PowerMock) — used only in nifi-cuioss-ui for NiFi web-context/servlet mocks where hand-rolled doubles are impractical; version-managed in the root pom
- **No raw `console.log`** in JavaScript — use the `log` utility from `utils.js` (`log.info`, `log.warn`, `log.error`, `log.debug`)
- **No commits without a pre-commit run** — the profile AUTO-FIXES (rewrites files in place); review what it changed and commit it. Always run the pre-commit profile then a clean install via the [Build Commands](#build-commands) executor: `python3 .plan/execute-script.py plan-marshall:build-maven:maven run --command-args "-Ppre-commit clean install -DskipTests"` then `python3 .plan/execute-script.py plan-marshall:build-maven:maven run --command-args "clean install"`
- **No hardcoded credentials or secrets**

## Orchestrator Ledger

The plan-marshall orchestrator ledger (epics, plan specs, queue, landings, inbox) is **local-only in this repository**. This repository is public, and the ledger describes unfixed defects — including security findings — with file-and-line pointers.

- **All orchestrator work lives in the shared ledger worktree** (`.plan/local/worktrees/_orchestrator`, branch `chore/orchestrator-ledger`, `orchestrator.use_worktree: true` in `.plan/marshal.json`), so ledger writes never touch the branch a session or plan is working on. Resolve its location with `orchestrator resolve-path`, never a cwd-relative `.plan/orchestrator/` path.
- **Never push the ledger and never merge any orchestrator aspect into this repository.** Do not run `/plan-orchestrator land`, do not push `chore/orchestrator-ledger`, do not open a PR from it, and do not commit `.plan/orchestrator/**` or `.plan/archived-orchestrators/**` on any other branch.
- This overrides the plan-marshall default, which lands the ledger on the base branch. Verbs that only read or write the worktree (`status`, `next`, `analyze`, `cleanup`, `resume`, …) are unaffected.

## Temporary Files

- Use `.plan/temp/` for ALL temporary files (covered by the agent's write permissions for `.plan/**` — avoids permission prompts)

## Deep Reference

See `doc/` for detailed architecture, configuration reference, guides, and step-by-step instructions. Key entry points: `doc/README.adoc` (documentation index), `doc/architecture/README.adoc` (module overview), `doc/reference/configuration.adoc` (all properties).

## Tool Usage

- Use proper tools (Edit, Read, Write) instead of shell commands (echo, cat)
- Never use Bash for file operations (find, grep, cat, ls) — use Glob, Read, Grep tools instead
