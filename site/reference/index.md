# Reference

Complete, dry lookup tables for Jolt 0.6.0. Every option, default, status code and endpoint here is taken from the source. For explanations and examples, use the [guides](../guides/index.md).

| Page | Covers |
|---|---|
| [Configuration](configuration.md) | Every `JoltConfig` method with default and valid range, `JoltConfig.defaults()` and `fromEnv()` with the environment variables it reads, plus `HotSwapOptions`, `McpOptions` and `AsyncActionOptions`. |
| [Built-in endpoints](endpoints.md) | Every endpoint Jolt can expose and how to enable it: `/_jolt/health`, `/_jolt/metrics`, `/_jolt/routes`, `/_jolt/openapi.json`, `/.well-known/llms.txt`, the MCP endpoint, AsyncAction routes and the `/_jolt/dev/*` dev plane. |
| [Error format](errors.md) | Plain and `application/problem+json` error responses, validation `422`, the status codes Jolt emits and when, and what is logged at which level. |
| [Modules](modules.md) | Each artifact (`jolt-core`, `jolt-auth`, `jolt-db`, `jolt-mcp`, `jolt-dev`, `jolt-archetype`) with coordinates, main types, dependencies and when to use it, plus `jolt-starter` and `examples/todos-solid`. |

Looking for something else?

- Task-oriented explanations: [Guides](../guides/index.md).
- First steps: [Getting started](../getting-started/index.md).
- Class-level API documentation: the Javadoc in the sources under `jolt-core/src/main/java/in/jolt`.
