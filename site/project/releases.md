# Release notes

Jolt follows semantic versioning. It is published to Maven Central under `io.github.thiru-1074`, and versions there are immutable. Every release has full notes in the repository and a GitHub release.

## 0.7.0

Opt-in HTTP/2, and fixes for bottlenecks found by reviewing an application built on 0.6.0: ordered SQLite writers, compressed static files, and password hashing that no longer stalls other requests. Adds `TxMode.READ_ONLY` and `Response.sendBytes`. ADRs 0045 to 0047.

[Full notes for 0.7.0](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/RELEASE-0.7.0.md) | [GitHub release](https://github.com/THIRU-1074/custom-Http-Server/releases/tag/v0.7.0)

## 0.6.0

Agentic server development, debugging, maintenance and governance (roadmap #120, Waves 0 to 4; ADRs 0033 to 0044). `jolt-core` still has zero runtime dependencies, and CI now enforces that.

[Full notes for 0.6.0](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/RELEASE-0.6.0.md) | [GitHub release](https://github.com/THIRU-1074/custom-Http-Server/releases/tag/v0.6.0)

## 0.5.1

Maven Central readiness release preparing all library modules for Central Portal publication under `io.github.thiru-1074` while keeping Java package names (`in.jolt.*`) unchanged.

[Full notes for 0.5.1](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/RELEASE-0.5.1.md) | [GitHub release](https://github.com/THIRU-1074/custom-Http-Server/releases/tag/v0.5.1)

## 0.5.0

Six features built for agent-driven development (issues #94 through #99, ADRs 0027 through 0032), keeping `jolt-core` at zero runtime dependencies and staying within the `llms.txt` and `llms-extras.txt` token budgets.

[Full notes for 0.5.0](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/RELEASE-0.5.0.md) | [GitHub release](https://github.com/THIRU-1074/custom-Http-Server/releases/tag/v0.5.0)

## 0.4.2

One issue, #88: idle keep-alive connections no longer hold the server's connection slots or a thread. ADR 0026.

[Full notes for 0.4.2](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/RELEASE-0.4.2.md) | [GitHub release](https://github.com/THIRU-1074/custom-Http-Server/releases/tag/v0.4.2)

## 0.4.1

Three issues: two gaps found while integrating BookMyShow (`from-bms`) and the catalog cache it asked for. ADRs 0024 and 0025.

[Full notes for 0.4.1](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/RELEASE-0.4.1.md) | [GitHub release](https://github.com/THIRU-1074/custom-Http-Server/releases/tag/v0.4.1)

## 0.4.0

Fifteen issues raised while building BookMyShow on Jolt (`from-bms`). ADRs 0014 to 0023.

[Full notes for 0.4.0](https://github.com/THIRU-1074/custom-Http-Server/blob/main/docs/RELEASE-0.4.0.md) | [GitHub release](https://github.com/THIRU-1074/custom-Http-Server/releases/tag/v0.4.0)

## Upgrading

Read the *Upgrade notes* section of each release between your version and the target. For 0.7.0 that covers compressed static responses, the new `TxMode.READ_ONLY` constant and the new last component of the `JoltConfig` record. For 0.6.0 it covers `Server.Hook` (it gained a `draining` field; the two-argument constructor still works), `Idempotency` refusals that now throw `HttpException`, and dev-plane routes, which now return `application/problem+json` errors and reject non-loopback `Origin` or `Host` headers.
