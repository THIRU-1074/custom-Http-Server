---
name: verify
description: Build and run the Jolt demo server and exercise a change. Use before committing or shipping a behaviour change.
---

1. From `jolt-http-server`, run `MAVEN_OPTS=-Xmx448m mvn -B compile`. Stop and report if it fails.
2. Start the server with `mvn -q compile exec:java` (demo app on port 5007).
3. Exercise the changed route or middleware with curl and check status codes and bodies.
4. Stop the server. Run only one build or server at a time.
5. Report the exact commands you ran and what you saw. Do not report success without them.
