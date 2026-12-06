---
name: Release checklist
about: Track one Maven Central release (CONSTITUTION.md rule 12)
title: "Release X.Y.Z"
labels: release
---

Version: `X.Y.Z` | Roadmap / milestone: #

Central versions are immutable. Do not tick a box you have not verified.

## Before the release PR merges
- [ ] Every roadmap issue for this version is closed or moved, and each public API addition has an ADR
- [ ] All poms, the archetype default `joltVersion` and the four `llms-extras.txt` copies say `X.Y.Z`
- [ ] `docs/RELEASE-X.Y.Z.md` written; README install snippet and roadmap updated
- [ ] `python scripts/jolt-check.py --full` passes locally
- [ ] Release PR CI is green on Ubuntu and Windows
- [ ] Reference app (`bookmyshow-jolt`) builds on the release candidate

## Publish (maintainer, or an agent on explicit maintainer instruction for this version)
- [ ] Release PR merged to `main`
- [ ] Annotated tag `vX.Y.Z` on the merged commit pushed
- [ ] `python scripts/release-guard.py` passes
- [ ] `mvn -B -P release clean deploy` uploaded and Central validation passed
- [ ] Maintainer pressed Publish in the Central portal
- [ ] Artifacts resolve from `repo1.maven.org` (jar, sources, javadoc, `.asc`)

## After
- [ ] GitHub release created from the tag with the release notes
- [ ] Reference app upgraded and its `TODO(jolt#N)` workarounds removed
- [ ] Follow-up issues filed for anything deferred
