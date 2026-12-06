# Jolt 0.5.1 release notes

Maven Central readiness release preparing all library modules for Central Portal publication under `io.github.thiru-1074` while keeping Java package names (`in.jolt.*`) unchanged.

## Maven Central preparation
- Switched Maven `<groupId>` from `in.jolt` to `io.github.thiru-1074` across the parent POM, library modules, examples, starters, archetype, and docs.
- Added required Central Portal POM metadata: `<scm><developerConnection>`, `<developer><name>`, and per-module `<name>` and `<description>`.
- Configured `examples/todos-solid` with `skipPublishing=true` (and skipped GPG signing in its `release` profile) so example artifacts are excluded from Central Portal bundles.
- Configured `jolt-archetype` `release` profile to attach a `-javadoc.jar` so Central Portal bundle validation succeeds.

## Verification
- `mvn -B clean verify` across all 8 modules: PASS.
- `mvn -B -P release verify -Dgpg.skip=true -DskipTests`: PASS across all modules with main, `-sources.jar`, and `-javadoc.jar` artifacts present for all 6 publishable modules.
- `python benchmarks/guard/token-guard.py`: PASS.
