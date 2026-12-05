# Getting started

Jolt is a small Java 21 HTTP framework with no runtime dependencies in its core. You register routes on an `App`, add middleware where you need it, and call `listen`. Handlers run on virtual threads, so you write plain blocking code.

This section takes you from an empty folder to a tested, running JSON API.

## What Jolt is good for

- Small to medium JSON APIs and internal services that you want to read in one sitting.
- Services that agents and humans both work on: routes carry typed contracts, can be exposed as MCP tools, and are described by generated `llms.txt` and OpenAPI files.
- Teams that want secure defaults (loopback bind, no internal details in 500 responses, bounded bodies and connections) without assembling a stack of libraries.

It is not a full-stack framework. There is no dependency injection and no ORM. You wire objects by hand in `main()`.

## The path

<div class="grid cards" markdown>

-   **Installation**

    JDK 21, Maven and Gradle coordinates for each module, the archetype, and JitPack.

    [Install Jolt](installation.md)

-   **Quickstart**

    Hello world in five minutes, a JSON endpoint, a typed POST, and your first test.

    [Start the quickstart](quickstart.md)

-   **Your first API**

    Build a notes API step by step: validation, problem+json errors, a capability-guarded write route, hot swap.

    [Build the notes API](tutorial.md)

-   **Project layout**

    What the archetype generates, what each file is for, and how to grow it one feature at a time.

    [See the layout](project-layout.md)

</div>

If you want a working project right now, generate one with the archetype (see [Installation](installation.md#generate-a-project)) and read [Project layout](project-layout.md).

## After getting started

- [Guides](../guides/index.md) cover each area in depth, starting with [routing](../guides/routing.md).
- [Reference](../reference/index.md) lists configuration, built-in endpoints and the error format.
