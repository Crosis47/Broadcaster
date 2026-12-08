# MC-XBOXLiveBroadcaster post-implementation audit

## 1. Executive Summary

**NOT READY · IMPLEMENT AND VALIDATE.** The residual work is bounded. Three operator-facing runtime paths still fail to recover or report their state correctly. Distribution also needs a repeatable build and hosted validation of staged release recovery. Correct those paths, close the narrower gallery gap, and use a single integrated release-candidate run. The existing architecture and test harness are sufficient.

**Review basis.** December 7, 2026, on fork `master` at `4dca53669585b57dbb962842b763831f22172a48`, verified against `origin/master`. The checkout advanced from `0dff1ba` during the audit when the release work already visible in the working tree landed as `4dca536`. The final build and findings use `4dca536`. I used the repository's [previous review and implementation plan](Broadcaster-Codebase-Review.md) to reconcile the nine implementation commits after `59dcef0`. Scope included core and both bootstraps, tests, configuration migration, persistence, HTTP and signaling boundaries, packaging, release workflows, and install surfaces. [Audited commit](https://github.com/Crosis47/MC-XBOXLiveBroadcaster/commit/4dca53669585b57dbb962842b763831f22172a48)

**Validation performed.** Windows Gradle 9.2.1 offline `clean build` using Temurin 21 and the repository's JDK 17 build-logic toolchain passed twice at the final commit. Of 183 test cases, 182 passed and one Windows junction case was skipped because junction creation was denied. Both Geyser packaging suites ran against the built extension. Standalone has no separate test source set in use. I also ran a Java 17 Standalone launch with rejected configuration and unavailable storage, a release-number exercise in a temporary Git repository, and a ZIP entry comparison across clean builds. Inspection confirmed Java 17 Core/Standalone and Java 21 Geyser entry-point bytecode, packaged Netty 4.1.141.Final metadata, and the expected SQLite, JLine and JNA native entries. A query of 34 Maven coordinates from packaged metadata and selected direct inputs returned no OSV matches. That sample excluded dependencies without identified Maven coordinates and Geyser's live host classpath. [OSV](https://osv.dev/)

**Prior findings closed at code level.** The broad gallery delete is gone. Account list writes precede child cleanup and use guarded replacement. Auth now coordinates initialization, and webhook failures have a separate boundary. Generation-owned bootstrapping, relay offer ownership, RTA renewal, staged publication, linked expiry, and SQLite teardown have concrete regression coverage. Retain the public custom relay hooks and legacy schema and YAML migrations. The current release work already removes the unused Configurate alias, the stale enum comment and the network-loaded Modrinth metadata lookup. Live service and platform limitations are in §5.

Throughout the report, `C/`, `G/` and `S/` denote the Java package roots under `core/src/main/java/com/rtm516/mcxboxbroadcast/core/`, `bootstrap/geyser/src/main/java/com/rtm516/mcxboxbroadcast/bootstrap/geyser/` and `bootstrap/standalone/src/main/java/com/rtm516/mcxboxbroadcast/bootstrap/standalone/`, respectively.

## 2. Remaining Findings

**P0 — 0 · P1 — 3 · P2 — 4 · P3 — 0.** P1 corrections are mandatory for release. The P2 build and release work and gallery correction have enough practical value to include in the plan. Each finding states how it was established.

### P1 — Correctness, reliability and UX

#### AUD-02 · Transient failures can suppress pending auto-friend requests indefinitely

- **Classification and disposition.** Introduced regression in the owned drain. Mandatory. **PATCH-02.**
- **Affected files and symbols.** `C/FriendManager.java`, [retryIntent and finishFailure](core/src/main/java/com/rtm516/mcxboxbroadcast/core/FriendManager.java#L591), `suppressRequest`, [pollFriendRequests](core/src/main/java/com/rtm516/mcxboxbroadcast/core/FriendManager.java#L632).
- **Evidence and impact.** Exhausting retries after transient I/O, 5xx, or a rate limit calls `finishFailure`, which suppresses every failed ADD while auto-friend is on. A successful poll retains suppression for requests still pending, and the same XUID is then excluded on every later poll. A service can recover while a legitimate request remains pending for the life of the manager. The existing bounded retry test exercises a queued ADD and stops before a later successful pending poll. This is a confirmed control-flow gap.
- **Correction and regression risk.** Keep bounded attempts and per-operation cooldowns, then allow a still-pending request to retry on a later eligible poll after transient exhaustion. Preserve suppression for genuinely terminal outcomes. Ensure frequent RTA events cannot bypass backoff. Risk is moderate around API traffic and terminal notifications. Cover repeated pending rows and recovery with the existing scripted clock and People responses.

#### AUD-03 · Failed sub-account cleanup cannot be retried through the remove command

- **Classification and disposition.** Incomplete previous storage and ownership fix. Mandatory. **PATCH-03.**
- **Affected files and symbols.** `SessionManager.addSubSession`, `SessionManager.removeSubSession`, `FileStorageManager.cleanup` and `AuthManager.loadCache`. [Account add](core/src/main/java/com/rtm516/mcxboxbroadcast/core/SessionManager.java#L923) · [Account removal](core/src/main/java/com/rtm516/mcxboxbroadcast/core/SessionManager.java#L970) · [Owned-file cleanup](core/src/main/java/com/rtm516/mcxboxbroadcast/core/storage/FileStorageManager.java#L254)
- **Evidence and impact.** The saved ID is removed and the in-memory attempt retired before `cleanup()` completes. The existing `cleanupFailureLeavesUnrelatedFilesAndDoesNotReportSuccess` test confirms the saved list is already empty when cleanup fails. On the next remove, both the registry lookup and saved ID are absent, so the command returns before cleanup. If the credential file was left behind by a filesystem failure, re-adding that same ID can load the previous sign-in. Operators have no command path to complete the removal once permissions or a file handle are fixed.
- **Correction and regression risk.** Make interrupted cleanup recoverable, preserving durable roster-first ordering, cancellation fencing and the owned-file boundary. Reuse the existing storage surface where practical. Never accept a retained credential as a fresh account after a known incomplete removal. Distinguish a cleanly missing ID from recoverable residue. Risk is moderate because this touches authentication data and restart semantics. Exercise a failed list write, repeatable cleanup after restored access, restart and re-add, and preservation of unrelated bytes.

#### AUD-04 · Platform setup failures bypass generation error handling

- **Classification and disposition.** Incomplete bootstrap fix, with an introduced success exit status for rejected configuration. Mandatory. **PATCH-04.**
- **Affected files and symbols.** `BroadcastLifecycle.restart`, `StandaloneMain.main`, `MCXboxBroadcastExtension.onPostInitialize`, the Geyser restart command and the `FileStorageManager` constructor. [Lifecycle](core/src/main/java/com/rtm516/mcxboxbroadcast/core/BroadcastLifecycle.java#L56) · [Standalone](bootstrap/standalone/src/main/java/com/rtm516/mcxboxbroadcast/bootstrap/standalone/StandaloneMain.java#L26) · [Geyser](bootstrap/geyser/src/main/java/com/rtm516/mcxboxbroadcast/bootstrap/geyser/MCXboxBroadcastExtension.java#L135)
- **Evidence and impact.** A Java 17 packaged run with `session.remote-port: 70000` logged a configuration error and exited with status 0. With valid config and an inaccessible cache directory layout, the manager supplier threw on the main thread before `createSession` could classify or log the failure. Geyser also calls `restart()` before assigning its lifecycle, and its catch excludes the storage constructor's failure type. The Geyser consequence is based on source. Service managers can record an invalid-config exit as successful, and a Geyser setup or restart failure lacks the normal lifecycle diagnostic and retry path.
- **Correction and regression risk.** Route expected manager-construction failures to explicit operator feedback, keep a coherent restartable or stopped generation, and return nonzero from the Standalone process for synchronous fatal setup. Preserve a successful deliberate stop, cancellation ordering and existing transient Xbox startup retries. Risk is moderate for restart and shutdown concurrency. Use a fail-once factory fixture and a packaged invalid-config test.

### P2 — Targeted hardening and release validation

#### AUD-01 · Both shipping JARs change bytes across identical clean builds

- **Classification and disposition.** Incomplete previous reproducibility fix. Include with the release patch. **PATCH-01.**
- **Affected files and symbols.** [core/build.gradle.kts](core/build.gradle.kts#L18), Configurate interface annotation processor, and [Shadow conventions](build-logic/src/main/kotlin/com.rtm516.mcxboxbroadcast.shadow-conventions.gradle.kts#L7). [release.yml](.github/workflows/release.yml#L86) performs asset verification.
- **Evidence and impact.** Two local `clean build` runs at `4dca536` with the same environment produced different SHA-256 values for both shipping JARs. A subsequent entry comparison isolated the change to the generated Configurate `interfaces/interface_mappings.properties` resource and its shaded counterpart. The only differing line was the processor's date comment. Entry names, order and archive metadata matched. An independent rebuild cannot verify released artifact identity by hash. The release action replaces same-named draft assets by default, then the workflow compares downloaded assets with that run's JARs. A hosted retry failure remains unverified. [Release action input contract](https://github.com/ncipollo/release-action/blob/v1/action.yml) · [Asset replacement implementation](https://github.com/ncipollo/release-action/blob/v1/src/ArtifactUploader.ts)
- **Correction and regression risk.** Normalize the generated mapping resource in the common build input before packaging, preserving all mappings and Shadow relocation. Keep strict byte verification for draft publication. Prove equality across independent same-commit and same-build-number builds. Risk is low if the change removes only the generated date comment. Losing or misrelocating a mapping would break configuration, so run config and packaged startup checks.

#### AUD-05 · A reserved build number can be mistaken for a published release boundary

- **Classification and disposition.** Introduced release bookkeeping regression. Include with the release patch. **PATCH-01.**
- **Affected files and symbols.** `release-version.py:select_version` and the tag reservation and release notes steps in `release.yml`. [Version script](.github/scripts/release-version.py#L15) · [Release workflow](.github/workflows/release.yml#L60)
- **Evidence and impact.** A scratch Git history with imported tag `166`, a reserved `167` without a published release, and a later commit returned `number=168 previous=167`. After adding tag `168`, a retry of `167` was rejected. The workflow uses `previous` as the exclusive release notes boundary. It therefore omits changes that had never shipped if an earlier draft was stranded. Rejecting stale attempts to publish over latest is intentional and should stay.
- **Correction and regression risk.** Distinguish the numeric reservation and the most recent published, valid release boundary. Keep the intentional upstream baseline for the fork's first release and define the recovery behavior for abandoned drafts. Risk is low to moderate around first-release and rerun behavior. Check both using temporary Git and stub release metadata.

#### AUD-06 · Release-only pull requests miss release validation

- **Classification and disposition.** Incomplete previous release validation. Include with the release patch. **PATCH-01.**
- **Affected files and symbols.** The path rules and build in `pullrequest.yml`, the release workflow and its two scripts, and the installation script in `egg-m-c-xbox-broadcast.json`. [PR workflow](.github/workflows/pullrequest.yml#L3)
- **Evidence and impact.** The PR workflow ignores the egg and release scripts and workflow. There is no tracked automated validation for release state transitions or the installer. A release-only PR can merge without exercising the code that reserves and publishes tags, stages artifacts, or replaces the Panel JAR. Public fork endpoints showed zero published releases and zero master workflow runs during the audit.
- **Correction and regression risk.** Extend the existing PR workflow with a small read-only release check triggered by these paths. Reuse stock tools, scratch repositories and one scripted fixture for fresh release, partial draft, published retry and invalid installer input. Keep workflow credentials and publication out of PR validation. Risk is low. [GitHub Actions path filter behavior](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#onpushpull_requestpull_request_targetpathspaths-ignore)

#### AUD-07 · Gallery destination checks are unenforced at fetch time

- **Classification and disposition.** Incomplete previous destination guard. Include the scoped hardening. **PATCH-05.**
- **Affected files and symbols.** `C/GalleryManager.java`, `getImage`, [send and resolvePublicImageHost](core/src/main/java/com/rtm516/mcxboxbroadcast/core/GalleryManager.java#L302), `isPublicImageAddress`.
- **Evidence and impact.** An image URL from an authenticated gallery response is checked with a separate DNS lookup. The checked addresses are discarded before the JDK client receives the hostname. The connection therefore has no binding to addresses the check approved. The authorization allowlist and redirect protection are present. The residual impact is an unenforced outbound-destination restriction for gallery image downloads, with no demonstrated incident or live misuse in the audit.
- **Correction and regression risk.** Use a policy that is enforced by the fetch, such as an explicit set of verified Persona and CDN destinations or a connection path that uses the checked destination while preserving TLS hostname verification. Keep approved bearer-token recipients unchanged, keep redirects disabled, and prevent uncertain gallery reads from causing writes. Risk is moderate for CDN compatibility. Reuse `GalleryManagerTest` and verify a real supported gallery separately. Avoid a new networking stack solely for this feature.

## 3. Residual Code Cleanup

| Item | Action and compatibility check | Assignment |
|---|---|---|
| Configurate's generated date comment | Remove the volatile comment during the build. Both artifacts must retain the mapping keys, values, resource lookup and relocation. It is generated metadata with no runtime contract. | AUD-01 · PATCH-01 |
| One suppression path for terminal and exhausted transient People outcomes | Replace the shared permanent suppression decision with outcome-appropriate behavior inside the current drain. Preserve rate limiting and restriction behavior. | AUD-02 · PATCH-02 |
| Gallery's disconnected preflight DNS policy | Remove the preflight if the replacement destination policy makes it redundant. Keep supported image sources, time and size budgets, and the existing credential boundary. | AUD-07 · PATCH-05 |

No additional production or dependency deletions are justified. Public response DTOs with zero internal callers, custom relay constructors and hooks, and other older public core entry points may be used by Manager or external consumers. Defer their removal. Retain platform-native assets and recovery fallbacks until platform evidence shows a practical reason to change them. Gradle's deprecation warning can wait until a Gradle upgrade is planned. No cleanup-only patch is warranted.

## 4. Optimized Implementation Run Order

PATCH-01 through PATCH-05 are independent. Start with release tooling so the later candidate can use its checks. Run TEST-01 after all mandatory corrections and included P2 work. One agent is sufficient for each task. Each block below is a complete prompt.

### PATCH-01 · Release identity and offline release checks

Recommended model **GPT-6.2 Sol (gpt-6.2-sol)**, reasoning **High**.

```text
In MC-XBOXLiveBroadcaster, repair release retry and validation at the current checkout. Inspect core/build.gradle.kts, build-logic/src/main/kotlin/com.rtm516.mcxboxbroadcast.shadow-conventions.gradle.kts, .github/workflows/{release,pullrequest}.yml, .github/scripts/{release-version.py,publish-modrinth.sh}, and the installer in egg-m-c-xbox-broadcast.json. Both Shadow JARs currently differ across independent clean builds because Configurate's generated interfaces/interface_mappings.properties contains a dated comment. Make the shared generated input deterministic while retaining all mappings and the shaded resource. Keep strict draft asset verification and reuse previously verified published assets. Distinguish a reserved tag from the published release notes boundary while retaining numeric version ordering, old-run latest protection and the imported baseline for the first fork release. Document how the operator handles a stranded draft. Make PRs that change those release surfaces run an offline, no-credentials check through the current PR workflow. Use scratch Git and stub metadata to cover fresh release, partial draft, published retry, an abandoned reservation followed by a new release, and installer rejection before replacement. Prefer stock tools and a single fixture. Prove the two same-commit, same-build-number clean builds produce equal shipping JAR hashes and that ConfigLoaderTest and the Geyser packaging tests still pass. Leave real tags, registries and releases untouched. Run git diff --check. Summarize changed files, actual improvements, validation results and any skipped, failed or deviated requirements.
```

### PATCH-02 · Restore auto-friend recovery after transient failures

Recommended model **GPT-6.2 Sol (gpt-6.2-sol)**, reasoning **Medium**.

```text
In MC-XBOXLiveBroadcaster, fix auto-friend recovery in core/src/main/java/com/rtm516/mcxboxbroadcast/core/FriendManager.java. Trace retryIntent, finishFailure, suppressRequest and pollFriendRequests. A pending ADD that exhausts transient retries is currently suppressed for every later poll while the row remains pending. After an eligible later poll, allow transiently exhausted requests to make progress. Preserve terminal suppression, bounded retries, Retry-After, independent add/remove cooldowns, request coalescing, explicit intent precedence and cancellation. Frequent RTA events must not cause a busy retry loop. Extend core/src/test/java/com/rtm516/mcxboxbroadcast/core/FriendManagerTest.java using its existing test clock and scripted Xbox responses. Cover a persistent pending row across transient exhaustion, cooldown and successful recovery, plus continuous terminal suppression and removal during backoff. Run :core:test for FriendManagerTest and git diff --check. Summarize changed files, actual improvements, validation results and any skipped, failed or deviated requirements.
```

### PATCH-03 · Make sub-account removal retryable after cleanup failure

Recommended model **GPT-6.2 Sol (gpt-6.2-sol)**, reasoning **High**.

```text
In MC-XBOXLiveBroadcaster, repair the cleanup-failure path in core/src/main/java/com/rtm516/mcxboxbroadcast/core/SessionManager.java (addSubSession and removeSubSession), storage/StorageManager.java and storage/FileStorageManager.java under the same core package as needed. A durable list removal currently succeeds before owned-file cleanup fails, and the next remove exits because the account is absent. Provide an idempotent recovery path so the operator can finish cleanup after access is restored, including after restart. Prevent re-add from silently reusing credentials left by a known incomplete removal. Preserve legacy ID spelling and file layout, canonical account containment and link handling, unrelated files, failed-list-write safety, and fencing of late login/auth writes. Avoid blanket directory deletion and avoid broad persistence redesign. Extend the existing core SubSessionStorageTest and SessionLifecycleTest fixtures for a controlled cleanup failure, restart and retry, re-add, and unchanged unrelated files. Verify a clean missing ID still reports correctly and an already-retired child cannot save after cancellation. Run the targeted suites and git diff --check. Summarize changed files, actual improvements, validation results and any skipped, failed or deviated requirements.
```

### PATCH-04 · Report fatal launcher setup through the lifecycle

Recommended model **GPT-6.2 Sol (gpt-6.2-sol)**, reasoning **High**.

```text
In MC-XBOXLiveBroadcaster, handle expected manager-construction/storage setup failures in core/src/main/java/com/rtm516/mcxboxbroadcast/core/BroadcastLifecycle.java and its entry points bootstrap/standalone/src/main/java/com/rtm516/mcxboxbroadcast/bootstrap/standalone/StandaloneMain.java and bootstrap/geyser/src/main/java/com/rtm516/mcxboxbroadcast/bootstrap/geyser/MCXboxBroadcastExtension.java. Review StandaloneLoggerImpl, FileStorageManager and the extension restart command as affected callers. Ensure a setup failure gives concise operator-facing context and leaves a coherent, stoppable or restartable lifecycle. Fatal synchronous Standalone config/setup must exit nonzero. A deliberate successful stop must still exit zero. Preserve existing device auth and transient startup retries, console command protections, stale generation fences, and exactly-once cleanup. Extend the existing core SessionLifecycleTest with a failing and then successful manager factory and reuse config fixtures. Run the lifecycle/config suites, build both JARs and exercise the packaged Standalone with an invalid port and unavailable cache in temporary directories. Report whether actual Geyser startup was exercised. Run git diff --check. Summarize changed files, actual improvements, validation results and any skipped, failed or deviated requirements.
```

### PATCH-05 · Enforce a gallery image destination policy at fetch time

Recommended model **GPT-6.2 Sol (gpt-6.2-sol)**, reasoning **Medium**.

```text
In MC-XBOXLiveBroadcaster, harden optional gallery image fetches in core/src/main/java/com/rtm516/mcxboxbroadcast/core/GalleryManager.java, especially getImage, send and resolvePublicImageHost. The current DNS preflight does not configure the connection destination. Choose an enforceable destination policy that preserves verified Persona and CDN sources and normal TLS hostname verification. An explicit verified-host policy is acceptable. Retain the exact credential-sharing boundary, HTTPS and no redirects, body and deadline limits, existing bounded download behavior and non-destructive handling of an unsupported or unreadable item. Remove the independent preflight if it is redundant. Reuse core/src/test/java/com/rtm516/mcxboxbroadcast/core/GalleryManagerTest.java and its fake exchange for approved media and skipped unsupported destinations. Keep gallery failures independent of broadcast readiness and update the Custom Image section in README.md if supported destinations change. Run GalleryManagerTest and git diff --check. Summarize changed files, actual improvements, validation results and any skipped, failed or deviated requirements, including the evidence for supported sources.
```

### TEST-01 · Verify the integrated release candidate

Recommended model **GPT-6.2 Sol (gpt-6.2-sol)**, reasoning **Medium**.

```text
Validate the integrated MC-XBOXLiveBroadcaster release candidate in the current checkout. Record its exact commit. Run ./gradlew clean build on JDK 21 with the JDK 17 build-logic toolchain and run the tracked release preflight checks. Reuse SessionLifecycleTest, FriendManagerTest, GalleryManagerTest, ConfigLoaderTest, the storage fixtures and both Geyser packaging suites. Exercise the Windows junction case in an environment that supports the fixture and confirm legacy Configurate, account cache and SQLite upgrades use copies. Inspect both Shadow JARs and repeat the same-input hash comparison; verify Java 17 Standalone and Java 21 Geyser entry points and their host/private dependencies. Use an authorized staging environment and an actual Bedrock client to test primary and linked account publication, listing, joins, signaling interruption and rejoin, RTA renewal, restart/shutdown, and optional showcase on a supported host. Exercise actual first-release and partial-draft retry behavior in a disposable distribution environment and smoke-test clean and failed Panel installs plus Linux AMD64 and ARM64 image startup/stop. Keep public publishing and real data outside the validation unless separately authorized. If any service or platform is unavailable, finish the remaining checks and identify the outstanding release gate explicitly. Summarize changed files if any, checks performed, actual results and any skipped, failed or deviated requirements.
```

## 5. Final Validation

| Layer | Required evidence |
|---|---|
| Targeted patch checks | Use the acceptance checks in each prompt. Match complete JAR hashes for the reproducibility correction. Cover permanent versus transient friend outcomes, cleanup after a durable removal, fatal startup status and the gallery credential boundary with existing fixtures. |
| Cross-component regression | Run `clean build` once on the integrated candidate. Check config migration, v4 auth cache and SQLite history on copies, stale request and generation cancellation, partial linked expiry, and relay activity persistence. Retain the Windows junction case in the release matrix. |
| Manual and platform-specific | Java 17 Standalone and a real target Geyser host on Java 21. Verify first startup and stop, local versus configured signaling, Xbox publication and real Bedrock discovery/join through both bootstraps, linked rejoin, forced signaling loss, and the 90-minute RTA-only renewal. Confirm the gallery on supported live hosts. Inspect the actual Geyser host class ownership and compile or smoke-test Manager/custom relay compatibility if that integration is intended for the release. |
| Distribution and release | In a disposable environment validate initial publication, partial draft repair, published rerun, build number and notes, and asset identity. Exercise the egg's clean install and failure path on Alpine and container startup/stop on Linux AMD64 and ARM64. Verify both named artifacts and corresponding image build metadata before advancing latest. Upstream Modrinth and Manager publish/dispatch should be checked through dry-run or authorized staging only. |

**Outstanding audit limitations.** Live Xbox publication, Bedrock joins and renewal, actual Geyser host loader behavior, the external Manager, Linux/ARM64 and Panel execution, and hosted publication were unverified. Docker and WSL access were denied in the managed Windows environment. The local junction test skipped, and Bash launch was denied for the shell check. The dependency lookup covers the identifiable sampled artifacts. The audit took no service-capacity measurements.

## 6. When to Stop Reviewing

Stop after the residual patches and one integrated release-candidate run. Patch tests are sufficient for the localized cleanup. Inspect only the changed behavior if a targeted check fails or the final Geyser/Bedrock or distribution run exposes a mismatch. The prior recovery fixtures already cover the intended targeted repair, renewal, rollover and cancellation, and the post-implementation audit did not find a reason to replace those designs. Dependency pruning, DTO deletion, executor tuning and a new test framework offer little benefit at this point. Another unrestricted review is unwarranted.

## 7. Release Readiness & Final Recommendation

**NOT READY.** Correct automatic friend recovery, sub-account removal recovery, and launcher failure reporting. Include the scoped build, release and gallery fixes in the same candidate. Before release, complete the live service, host/platform and distribution checks listed in §5, including repeatable artifact identity and the junction case.

**IMPLEMENT AND VALIDATE.** Defer public API cleanup, capacity tuning, Gradle deprecation work and additional architecture changes. The planned corrections and one documented candidate validation run are sufficient grounds to end this review cycle once the release gates pass.

