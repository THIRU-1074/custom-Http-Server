# Jolt 0.7.0 release notes

Opt-in HTTP/2, and fixes for bottlenecks found by reviewing an application built on 0.6.0 (ADRs 0045 to 0047). `jolt-core` still has zero runtime dependencies.

## HTTP/2 (#135, #136, #137; ADR 0045)
- `JoltConfig.http2(true)` turns it on; it is off by default. With TLS the server negotiates `h2` through ALPN, and on cleartext it accepts prior-knowledge h2c. `Request.protocol()` reports the version.
- Handlers, `stream()`, `sse()` and error mapping work as on HTTP/1.1. WebSocket stays on HTTP/1.1. HTTP/3 needs a proxy.
- Request limits also apply to HTTP/2, with fixed budgets against rapid resets and control-frame floods.

## SQLite under load (#145, #146; ADR 0046)
- Writers on one `Db` queue in order and wait without a pooled connection or a carrier thread. With 16 concurrent writers on 2 carriers, an unrelated request went from a p99 of 2,468 ms to 1.31 ms. With a single carrier there is no gain.
- `busyTimeout` is now a real limit. `busyTimeout(200ms)` used to wait about 5 seconds, because the driver's own wait ran first.
- `TxMode.READ_ONLY` runs several queries over one snapshot and rejects writes.

## Responses (#147, #149; ADR 0047)
- `Compress.gzip()` now compresses static files and `sendFile` responses. It used to skip all of them. Media, fonts, PDF, archives, partial responses and unknown binary downloads are left alone.
- `Response.sendBytes(contentType, bytes)` gives bytes in memory, such as a database blob, the same `ETag`, 304 and `Range` handling as a file.

## Authentication (#148)
- `PasswordHasher` hashes on a platform thread when called from a virtual thread, at most one per CPU. During 8 parallel logins on one carrier, the median latency of an unrelated request went from 416 ms to 10.5 ms.

## Also in this release
- A documentation site: https://thiru-1074.github.io/custom-Http-Server/
- Contribution, governance and security documents rewritten for newcomers.

## Upgrade notes
- Static text responses are compressed for clients that accept gzip when `Compress.gzip()` is registered. Those responses have `Vary: Accept-Encoding` and no `Accept-Ranges`. Compression runs on every full response: about 8.5 ms of CPU for a 255 KB script on the development machine.
- `TxMode` has a new constant, `READ_ONLY`. An exhaustive `switch` over it needs a new case.
- `JoltConfig` has a new last record component, `http2`. Code that calls its canonical constructor must pass it; code that uses `defaults()` and the setters is unaffected.
- Writes in a `DEFERRED` transaction do not join the SQLite writer queue. Use `IMMEDIATE` for transactions that write.

Timings in these notes were taken on one Windows machine with 12 logical CPUs and JDK 24, with client and server on the same host. They are indicative only.
