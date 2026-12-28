# Security Policy

 SMILE takes the security seriously. Thanks for helping make SMILE safe for everyone.

## Supported Versions

We currently support security fixes for the latest stable release and selected Long-Term Support (LTS) versions for earlier Java baselines.

| Version | Java Baseline | Supported          | Status / Notes                                       |
|---------|---------------|--------------------|------------------------------------------------------|
| 7.x     | Java 25       | :white_check_mark: | Current active release line                          |
| 6.x     | Java 25       | :x:                | End-of-Life (EoL) — superseded by 7.x                |
| 5.x     | Java 25       | :x:                | End-of-Life (EoL) — superseded by 7.x                |
| 4.4.x   | Java 21       | :white_check_mark: | Supported for Java 21 LTS environments               |
| < 4.4   | Java 21       | :x:                | End-of-Life (EoL) — upgrade to 4.4.x                 |
| 3.1.x   | Java 8 / 17   | :white_check_mark: | Supported for Java 8 / 11 / 17 LTS environments      |
| < 3.1   | Java 8        | :x:                | End-of-Life (EoL) — upgrade to 3.1.x                 |

**End-of-Life (EoL) & Commercial Support Notice:** With the release of SMILE 7.x, the 5.x and 6.x release lines have reached End-of-Life (EoL) and no longer receive public security patches or maintenance updates. Organizations requiring guaranteed CVE resolution SLAs, security backports, or commercial IP indemnification across supported or legacy versions can obtain commercial licensing and support at [https://www.aihalo.dev/licensing.html](https://www.aihalo.dev/licensing.html) or by contacting [sales@aihalo.dev](mailto:sales@aihalo.dev).

## Reporting a Vulnerability

If you believe you have found a security vulnerability in SMILE, please report it to us through coordinated disclosure.
Please do not report security vulnerabilities through public GitHub issues, discussions, or pull requests.
SMILE repository has private vulnerability reporting enabled. Please follows the instructions:

1. On GitHub, navigate to the main page of the repository.
2. Under the repository name, click **Security**.
3. Click **Report a vulnerability** to open the advisory form.
4. Fill in the advisory details form.
5. At the bottom of the form, click **Submit report**.
6. Optionally, click **Start a temporary private fork** if you want to start to fix the issue.

Please include as much of the information listed below as you can to help us better understand and resolve the issue:

- The type of issue (e.g., buffer overflow, SQL injection, or cross-site scripting)
- Full paths of source file(s) related to the manifestation of the issue
- The location of the affected source code (tag/branch/commit or direct URL)
- Any special configuration required to reproduce the issue
- Step-by-step instructions to reproduce the issue
- Proof-of-concept or exploit code (if possible)
- Impact of the issue, including how an attacker might exploit the issue

This information will help us triage your report more quickly.

## Dependency Alert Triage Policy

GitHub Dependabot scans every configuration of the Gradle build, including
`compileOnly`, `testImplementation`, and build-tooling classpaths, so its alert
count is larger than the set of dependencies that actually ship in SMILE
artifacts. Alerts are triaged against the following rules, which define when an
alert is fixed versus dismissed (Security > Dependabot > "Dismiss alert"):

1. **Published-artifact dependencies get prompt fixes.** Anything that lands in
   a published POM as `api` or `implementation` — e.g. Jackson, commons-codec,
   slf4j, Arrow, sqlite-jdbc — is bumped through `gradle/libs.versions.toml`
   (and the matching sbt declaration) as soon as a fixed version is available.

2. **`compileOnly` and test-only dependencies are not exposure.** The `spark`
   module, for example, declares Apache Spark as `compileOnly` +
   `testImplementation`: Spark never appears in any published POM, and its jars
   run only in maintainer test environments. Alerts against such trees are
   dismissed as "Risk is tolerable" unless a fix drops in cleanly via a Gradle
   constraint without breaking the host library's own version coupling.

3. **Build tooling is not product.** Alerts against Gradle itself, Gradle
   plugins, or `buildSrc` convention plugins are dismissed as "Used in tests /
   no fix intended". They affect CI and maintainer machines only and are
   version-pinned deliberately. The `ignore:` rules in `.github/dependabot.yml`
   prevent new update PRs for these; existing alerts still require explicit
   dismissal.

4. **Dismissals carry justification.** Every dismissal comment states the
   bucket above and the reason, so the Security tab remains an audit trail
   rather than a silenced one.

When in doubt whether a dependency ships in artifacts, check with
`./gradlew :<module>:dependencies --configuration runtimeClasspath`: only
`runtimeClasspath` contents (transitively, through `api`/`implementation`
scopes) are published exposure.
