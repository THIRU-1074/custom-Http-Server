# Architecture decisions

Every public API addition in Jolt is recorded as an Architecture Decision Record (ADR) before it ships ([Constitution](contributing.md#the-constitution) rule 6). An ADR states the context, the decision and its consequences, and it is the place to look when you want to know *why* something works the way it does.

| Decision |
|---|
| [ADR 0001: Java 21, multi-module Maven, zero-dependency core](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0001-java21-multimodule-zero-dependency.md) |
| [ADR 0002: Express-parity API growth](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0002-express-parity-api-growth.md) |
| [0002: SOLID support without a DI container](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0002-solid-support.md) |
| [ADR 0003: raise the llms.txt budget for the v0.3 feature set](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0003-llms-txt-budget-for-v0.3.md) |
| [ADR 0004: Routing, parameter, validation and error-shape API growth](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0004-routing-validation-api.md) |
| [ADR 0005: Protocol and body API growth](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0005-protocol-body-api.md) |
| [ADR 0006: security headers, roles, password hashing and test sessions](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0006-security-auth-testing-api.md) |
| [ADR 0007: split optional features into llms-extras.txt](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0007-llms-extras.md) |
| [ADR 0008: response-side features and their API growth](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0008-response-features-api.md) |
| [ADR 0009: tooling and ecosystem modules](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0009-tooling-modules.md) |
| [ADR 0010: Transport and observability API growth](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0010-transport-observability-api.md) |
| [ADR 0011: route constraints, request ids, sessions, CSRF and refresh tokens](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0011-routing-security-extras-api.md) |
| [ADR 0012: repeated query parameters and app lifecycle hooks](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0012-query-and-lifecycle-api.md) |
| [ADR 0013: Idempotency-Key middleware](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0013-idempotency-api.md) |
| [ADR 0014: jolt-db migrations and booking primitives](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0014-db-booking-api.md) |
| [ADR 0015: pagination helper and nested validation](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0015-pagination-and-nested-validation.md) |
| [ADR 0016: static files and templates from the class path](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0016-classpath-resources.md) |
| [ADR 0017: Webhook signature verification middleware](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0017-webhook-signature-api.md) |
| [ADR 0018: Scheduled and background tasks](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0018-scheduled-tasks-api.md) |
| [ADR 0019: Application configuration loader](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0019-application-config-api.md) |
| [ADR 0020: JoltTest support for streaming and SSE](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0020-jolttest-streaming-api.md) |
| [ADR 0021: App-defined metrics and health checks](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0021-app-metrics-and-health-api.md) |
| [ADR 0022: SSE event ids and Last-Event-ID](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0022-sse-event-ids-and-resume.md) |
| [ADR 0023: Pub/sub hub for SSE and WebSocket](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0023-pub-sub-hub.md) |
| [ADR 0024: One error path for stock rejections, request-aware error mappers](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0024-error-path-problem-json-and-request-aware-mappers.md) |
| [ADR 0025: In-memory TTL cache with single-flight loading](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0025-ttl-cache.md) |
| [ADR 0026: Keep-alive poller](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0026-keep-alive-poller.md) |
| [ADR 0027: Compile-time Capability Scopes and Exhaustive Sealed Route Outcomes](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0027-capability-scopes-and-sealed-outcomes.md) |
| [ADR 0028: Zero-Drift Contract Emitter](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0028-zero-drift-contract-emitter.md) |
| [ADR 0029: Conflict-Free Vertical Feature Slices and Namespaced Migrations](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0029-vertical-feature-slices-and-namespaced-migrations.md) |
| [ADR 0030: Sub-100ms In-JVM Incremental Hot-Swap and Dev Control Plane](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0030-in-jvm-hotswap-and-dev-control-plane.md) |
| [ADR 0031: Durable Resumable AsyncAction Endpoints](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0031-durable-async-action-endpoints.md) |
| [ADR 0032: Transactional Plan & Apply (Dry-Run Preview + Signed ConfirmToken)](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0032-transactional-plan-and-apply.md) |
| [ADR 0033: AI-driven development constitution and 3-sheet progressive disclosure](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0033-ai-driven-development-constitution-and-guidelines.md) |
| [ADR 0034: JoltTest failure diagnostics and fluent helpers](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0034-jolttest-diagnostics-and-ergonomics.md) |
| [ADR 0035: Request FlightRecorder, Route Metadata Propagation, and Reusable Lifecycle Hooks](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0035-request-flight-recorder-and-dev-traces.md) |
| [ADR 0036: Typed MCP schemas, annotations, opt-in resources, and dev MCP bridge](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0036-typed-mcp-schemas-resources-and-dev-bridge.md) |
| [ADR 0037: HotSwapServer v2 Lifecycle, Resource Watching, Dev MCP, and Incremental Compilation](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0037-hotswap-v2-lifecycle-resources-and-incremental-compile.md) |
| [ADR 0038: Contract Drift Verification, OpenAPI Feature Metadata, and Route Audit](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0038-contract-drift-verification-and-route-audit.md) |
| [ADR 0039: Structured JSON Request Logging (`Logger.json()`)](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0039-structured-json-request-logging.md) |
| [ADR 0040: Jolt DB Migration Baseline, Status/Validation, and Opt-In Query Timing](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0040-jolt-db-migration-status-and-query-timing.md) |
| [ADR 0041: Dev State Snapshots, Row Diffs, and Restore](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0041-dev-state-snapshots-and-diff.md) |
| [ADR 0042: DevClock, On-Demand Task Triggers, and Dev Fault Injection](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0042-dev-clock-task-triggers-and-fault-injection.md) |
| [ADR 0043: Redacted Dev Capture and Trace-to-Test Regression Generator](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0043-trace-to-test-regression-generator.md) |
| [ADR 0044: Core Lifecycle Draining, Hub Ergonomics, Health Snapshots, and Raw Query Access](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0044-core-lifecycle-hub-health-and-query-ergonomics.md) |
| [ADR 0045: Opt-in HTTP/2 transport](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0045-http2-transport.md) |
| [ADR 0046: SQLite writer queue and READ_ONLY transactions](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0046-sqlite-writer-queue-and-read-only-transactions.md) |
| [ADR 0047: `Response.sendBytes` and compressed static files](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr/0047-send-bytes-and-compressed-static-files.md) |

ADRs live in [`docs/adr/`](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/adr). Before you add a new one, check the highest existing number.
