# Releasing to Maven Central

Jolt publishes live to Maven Central under `io.github.thiru-1074` (first shipped with `0.5.1`). The root `pom.xml` defines an inactive `release` profile using `maven-source-plugin`, `maven-javadoc-plugin`, `maven-gpg-plugin`, and `org.sonatype.central:central-publishing-maven-plugin:0.12.0`.

You can verify the release packaging locally without signing via `mvn -B -P release verify -Dgpg.skip=true` (or `python scripts/jolt-check.py --full`).

## 1. Namespace and coordinates

Central only accepts a `groupId` whose namespace you control:

- `io.github.thiru-1074` is verified via GitHub ownership on Sonatype Central.
- Java packages remain `in.jolt.*`; they do not need to match the Maven `groupId`.
- JitPack coordinates (`com.github.THIRU-1074.custom-Http-Server:<module>`) remain available for existing JitPack users.

## 2. Central account and token

1. Sign in at https://central.sonatype.com with GitHub or email.
2. Confirm `io.github.thiru-1074` under Namespaces.
3. Open Account -> Generate User Token and save the username and password.

## 3. GPG key

```
gpg --full-generate-key
gpg --list-secret-keys --keyid-format LONG
gpg --keyserver keyserver.ubuntu.com --send-keys <KEYID>
gpg --keyserver keys.openpgp.org --send-keys <KEYID>
```

Central verifies the public key against those keyservers. Back up the private key and its revocation certificate offline.

The current release-signing key is `DB67D25399A7ECFDB6A84E333B9EE8869A883BBF` (`3B9EE8869A883BBF`, created 2026-12-05, expires 2029-12-04). The original `99DF2114` key from 0.5.x is retired because its passphrase was lost. Select the signing key explicitly with `-Dgpg.keyname=3B9EE8869A883BBF`, and keep the passphrase in a password manager.

### Windows (`gpg-agent` and loopback pinentry)

The `release` profile passes `--pinentry-mode loopback` to `gpg` and reads `GPG_PASSPHRASE` from the environment. On Windows (Gpg4win):

1. Ensure `gpg` is on `PATH` and `gpgconf --launch gpg-agent` succeeds.
2. Add `allow-loopback-pinentry` to `%APPDATA%\gnupg\gpg-agent.conf` and reload with `gpgconf --kill gpg-agent` if non-interactive signing prompts or fails.
3. Set `$env:GPG_PASSPHRASE="..."` in PowerShell (or `export GPG_PASSPHRASE=...` in Git Bash) before running Maven.

## 4. Maven settings

`~/.m2/settings.xml` (never committed):

```xml
<settings>
  <servers>
    <server>
      <id>central</id>
      <username>TOKEN_USERNAME</username>
      <password>TOKEN_PASSWORD</password>
    </server>
  </servers>
</settings>
```

## 5. Release controls

Publishing is governed by [CONSTITUTION.md](../CONSTITUTION.md) rule 12. Central versions are immutable, so every layer below must hold:

| Control | Enforced by |
|---|---|
| Release version only (no `-SNAPSHOT`, no qualifier) | `maven-enforcer-plugin` `requireReleaseVersion` in the `release` profile, and `release-guard.py` |
| All modules, the archetype default `joltVersion` and the four `llms-extras.txt` copies agree | `release-guard.py` |
| Clean tree, `HEAD` is the annotated tag `vX.Y.Z`, `HEAD` is on `origin/main` | `release-guard.py` |
| Every CI check on `HEAD` succeeded | `release-guard.py` (reads GitHub check runs with `gh`) |
| `docs/RELEASE-X.Y.Z.md` exists | `release-guard.py` |
| Version not already on Central | `release-guard.py` (HTTP check against `repo1.maven.org`) |
| Guard runs before any upload | `exec-maven-plugin` in the root module's `deploy` phase, ahead of `central-publishing-maven-plugin` |
| Human approval of the final release | `autoPublish=false`: a maintainer presses Publish in the Central portal |
| No credentials in CI | Central token and GPG key live only in the maintainer's `~/.m2/settings.xml` and keyring |
| Tracked checklist | a **Release checklist** issue (`.github/ISSUE_TEMPLATE/release.md`) per version |

Run `python scripts/release-guard.py` by hand before deploying; it prints every failing control.

## 6. Release

1. Open a **Release checklist** issue for the version and work through it.
2. Set the release version in all poms (drop any `-SNAPSHOT`), update `jolt-archetype` default `joltVersion` and `llms-extras.txt`, write `docs/RELEASE-X.Y.Z.md`, and merge the release PR once CI is green.
3. On the merged `main` commit: `git tag -a vX.Y.Z -m "Jolt X.Y.Z"` and `git push origin vX.Y.Z`.
4. Run `python scripts/release-guard.py`, export `GPG_PASSPHRASE`, then run `mvn -B -P release clean deploy -Dgpg.keyname=3B9EE8869A883BBF`. The guard runs again inside Maven before upload.
   - `examples/todos-solid` lives in the `examples` profile (`activeByDefault=true`). Passing `-P release` automatically deactivates default-active profiles, so `examples/todos-solid` is excluded from the release reactor while `jolt-core`, `jolt-auth`, `jolt-mcp`, `jolt-db`, `jolt-dev`, and `jolt-archetype` are built, signed, and staged.
5. `autoPublish` is `false`. Open https://central.sonatype.com/publishing/deployments, confirm validation passes, then click Publish. Create the GitHub release from the tag with the release notes and close the checklist issue.

## 7. Roll back

- A deployment that is validated but not yet published: click Drop in the Deployments page. Nothing is released.
- After publishing, Central versions are immutable and cannot be deleted. Fix forward: publish `X.Y.Z+1` and note the bad version in the release notes.
- A leaked token: revoke it in Account and generate a new one. A leaked GPG key: revoke it with the saved certificate and publish a new key.
