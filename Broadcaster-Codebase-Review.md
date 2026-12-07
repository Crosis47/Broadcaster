# MCXboxBroadcast codebase review and implementation plan

## 1. Executive Summary

The consolidated `master` has targeted NetherNet repair, RTA renewal, effective Geyser signaling-port selection, and packaged authentication isolation, with 27 passing tracked tests. The most serious remaining issues are sub-account storage cleanup without a verified ownership boundary and showcase updates that delete unrelated gallery media. The main reliability problems are missed membership updates across recovery, bootstrap and sub-account tasks that can outlive their owners, unbounded friend retry paths, and shared expiry state lost after partial removal. The patch order reuses the merged lifecycle and artifact tests and keeps the existing recovery, endpoint, and packaging changes as regression baselines.

**Review basis.** Reviewed the tracked hard-fork tree at `59dcef0535a4e8e09d4e582254fd013e1242145e` on `master` and verified that the hard fork's remote `master` matched on December 7, 2026. Reconciled the prior comparison point `9ffd572` against the merged changes, reread the changed runtime/build paths and affected callers, and verified that previously reviewed storage, gallery, friend, webhook and config-loader implementations still match that baseline. Scope covers 65 Java files (59 production/template files and six test classes), Gradle and Shadow, CI/release workflows, YAML migrations, the SQLite schema, platform resources, the panel egg and README. Detailed review excluded generated files, vendored bodies, account data and credentials. [Reviewed master commit](https://github.com/Crosis47/MC-XBOXLiveBroadcaster/commit/59dcef0535a4e8e09d4e582254fd013e1242145e)

**Validation performed.** Windows Gradle 9.2.1 offline `clean build` with JDK 21 and the build-logic JDK 17 toolchain passed. Gradle ran 25 core and two Geyser tests with zero failures or skips. Standalone produced its Shadow JAR and has no separate test sources. Rebuilt JAR entries and resolved dependency graphs were inspected. OSV queries covered 35 Maven coordinates from packaged metadata and selected resolved inputs. Live Xbox, Geyser and Bedrock, Linux/ARM64, publication, external Manager integration and actual Geyser host-class ownership remain unverified. The public hard-fork API returned no release or master workflow results at review time. Absence of results establishes neither a successful release nor the cause. [OSV](https://osv.dev/) · [Hard-fork releases](https://github.com/Crosis47/MC-XBOXLiveBroadcaster/releases)

**Source paths.** `C/` means `core/src/main/java/com/rtm516/mcxboxbroadcast/core/`, `G/` means `bootstrap/geyser/src/main/java/com/rtm516/mcxboxbroadcast/bootstrap/geyser/`, and `S/` means `bootstrap/standalone/src/main/java/com/rtm516/mcxboxbroadcast/bootstrap/standalone/`. CP markers reference validation checkpoints in §8. Stable finding and patch IDs are retained where still actionable. Gaps identify work already incorporated.

### Previous findings addressed on master

| Prior finding | Evidence and remaining scope |
|---|---|
| P1-03 · Geyser authentication isolation | `AuthHttpClientFactory`, decoder relocation and required notices are in the rebuilt extension. `GeyserAuthPackagingTest` passed decoding and class-resolution assertions. Keep the test in CI and verify live Geyser startup in CP7. |
| P1-05 · Effective signaling endpoint and diagnostics | Geyser auto selects its TCP signaling port with Bedrock listener fallback. `PingUtilTest` passed reachable-without-status, missing route and refused connection cases. Explicit endpoint validation before background startup remains in P1-04. |
| P1-06 · Targeted NetherNet repair and RTA renewal | Master coordinates recovery, preserves healthy RTA and its renewal deadline, waits for a fresh TURN-ready transport, and honors rate limits on covered session paths. Twenty lifecycle tests passed, including the MOTD case and recovery/renewal scenarios. Initial bring-up and missed membership work are tracked separately under P1-04 and P1-14. |
| Portions of P1-04, P1-07, P1-08 and P1-13 | Post-auth MOTD fallback, the Geyser null guard and timeout message, status-first handle parsing, root idle teardown, and active relay close tracking are present. The findings below retain the remaining distinct defects. |
| TEST-01 · First tracked test runner | Both Java modules already use JUnit Jupiter 5.14.2 through the catalog. Core includes legacy expiry config migration. New tests belong in the existing suites. |

## 2. Prioritized Action Items

### P0 · Critical data loss, security or stability

#### P0-01 · Confine sub-account writes and cleanup to account-owned files

- **Affected** `C/storage/FileStorageManager.java` (`subSession`, `cleanup`), `C/SessionManager.java` (`startSubSession`, `removeSubSession`, `deleteSubSessionCache`, saved IDs), `G/MCXboxBroadcastExtension.java` and `S/StandaloneLoggerImpl.java` (`accounts`).
- **Problem and impact** Console IDs and persisted IDs reach `Paths.get(cacheFolder, id)` directly. The resulting storage can create and write folders and recursively enumerate them for deletion without verifying that they belong to that sub-account. A mistaken ID can affect the primary cache, config, or sibling data. Console access is already guarded in Geyser. The destructive storage boundary is the issue.
- **Fix** Validate IDs on input and load and enforce canonical account-root containment, link handling, and an account-owned deletion boundary at storage. Preserve valid existing paths and surface rejected IDs or cleanup failures. Delete only owned artifacts and remove an empty account directory when safe.
- **Dependencies / related / risk / validation / owner** None / P1-01 / medium, old IDs and filesystem differences / CP1 with saved IDs, isolated temp directories, account files and unrelated sentinels / **PATCH-01**.

#### P0-02 · Preserve unrelated Xbox gallery media during showcase updates

- **Affected** `C/GalleryManager.java` (`setShowcase`, `uploadImage`, `deleteImage`), `C/SessionManagerCore.java` (`createSession`), `README.md` (Custom Image).
- **Problem and impact** Once a matching or uploaded ID is obtained, `setShowcase` calls `deleteImage` for every other returned image. No ownership or previous-upload check protects other media, and delete results are ignored. Adding the documented screenshot can permanently remove unrelated account media if present in the gallery result.
- **Fix** Remove the broad cleanup. Preserve featured-image behavior using the supported service operation or upload flag. Limit any retirement to an explicitly identified Broadcaster-owned item after confirmed replacement, only if the API requires it and ownership can be verified. Give operators a clear outcome when the service cannot confirm a new featured image.
- **Dependencies / related / risk / validation / owner** None / P2-01 / medium, external gallery semantics / CP1 fake responses assert unrelated image IDs are untouched and verify display with a disposable account before claiming the live flow works / **PATCH-02**.

### P1 · Reliability, correctness, performance or usability

#### P1-01 · Commit caches and saved sub-account IDs atomically

- **Affected** `C/storage/FileStorageManager.java` (`write`), `C/AuthManager.java` (`saveToCache`, invalid-grant handling), `C/SessionManager.java` (`savedSubSessions`, `updateSavedSubSessions`, `removeSubSession`).
- **Problem and impact** Direct overwrite can leave truncated JSON after interruption, and `savedSubSessions` conflates failed reads with empty storage while JSON `null` can escape as an NPE. `updateSavedSubSessions` reports success after a write error, allowing `removeSubSession` to delete the cache and announce success while the saved ID survives and comes back on restart.
- **Fix** Replace JSON from a same-directory temp file using atomic replacement where supported and explicit failure handling. Treat absent, empty and unreadable/corrupt lists distinctly. Preserve the last usable state, serialize persistence changes, and tie success and destructive follow-up to the actual durable result. Keep the existing filenames and intentional invalid-grant reset behavior.
- **Dependencies / related / risk / validation / owner** None / P0-01, P1-08 / medium, compatibility and failure ordering / CP1 old files, JSON null, simulated write failure, cache preservation and restart / **PATCH-01**.

#### P1-02 · Make Xbox authentication single-owner and fail explicitly

- **Affected** `C/AuthManager.java` (`initialise`, `getManager`, `getCachedManager`, `refreshTokens`, listener setup and profile accessors), `C/SessionManagerCore.java` (`init`, credential accessors).
- **Problem and impact** The merged lifecycle uses cached manager access to retrieve the credential it needs. Initial sign-in and the other broad access paths still assign the manager before required refreshes succeed, swallow cancellation or other failures, and continue to refresh or return incomplete state. A retry can attach cache/device listeners again. A failed sign-in can produce a secondary null dereference, duplicate work, or stale state reused by the next caller.
- **Fix** Publish readiness after required authentication, preserve typed failure and interruption, register one listener set per generation, and reuse the existing per-operation credential lookup after readiness. Retain v4 migration and the deliberate single invalid-grant re-login. Handle age-verification requirements through the service's supported flow and show the actionable message once.
- **Dependencies / related / risk / validation / owner** PATCH-01 / P1-04, P1-11 / high, cache and refresh callbacks / CP2 cached, migrated and fresh auth, cancellation, one callback per refresh, retained cache on transient failure / **PATCH-04**.

#### P1-04 · Own initial startup, restart and shutdown per launcher generation

- **Affected** `G/MCXboxBroadcastExtension.java` (`restart`, post-init task, probe callback, ping event, `tick`) · `S/StandaloneMain.java` (`main`, `restart`, periodic update) · `S/StandaloneLoggerImpl.java` (`runCommand`) · `C/SessionManagerCore.java` (`init`, `startLifecycle`).
- **Problem and impact** Geyser task callbacks re-read mutable `sessionManager` and copy four MOTD/count fields independently. Early restart/commands can dereference unset state. Both launchers parse explicit port text without shared validation. Initial retryable auth/session failures occur before `startLifecycle` and exit the creation attempt. Standalone stops before the console starts on a thrown creation exception. Its tick also reports success when `checkConnection` skipped the write. The JVM exit path does not explicitly stop the manager.
- **Fix** Validate the effective endpoint before auth, bind startup, probes and ticks to one generation, publish complete server-detail snapshots and cancel stopped generations. Preserve Geyser TCP auto selection, authenticated MOTD fallback, timeout wording and configured last-known details behavior. Retry appropriate initial transport/publication failures within existing retry bounds and cooldown, surface terminal setup or auth failures, and report success only on confirmed writes. Make pre-ready commands and process stop safe.
- **Dependencies / related / risk / validation / owner** PATCH-04–06 / P1-08, P2-05 / high, launcher and scheduler ownership / CP4 port/override, initial transient success, terminal failure, stale tick/probe, command arity and stop / **PATCH-07**.

#### P1-07 · Validate session, RTA and social responses before consuming them

- **Affected** `C/SessionManagerCore.java` (`publishSession`, `socialSummary`, `updatePresence`), `C/SessionManager.java` (`writeSession`, `updateNonces`, `listSessions`), `C/RtaWebsocketClient.java` (`onMessage`), `C/models/ws/MessageType.java`.
- **Problem and impact** Handle status is now checked before JSON, but blank IDs pass. Membership GET checks rate-limit status and assumes success shape afterward. Non-2xx, missing members or nested fields, and invalid data can escape processing. RTA indexes and casts unchecked frames, switches on a nullable type, and accepts any subscription frame with an ID without checking sequence/status. Social summary can be null or imply zero friends on a failure. Presence can immediately reschedule when the heartbeat is nonpositive and logs success on failure.
- **Fix** Validate status, required success fields, and frame type/sequence before changing state. Report unavailable counts explicitly, accept permitted optional data, keep causes and interruption, and bound heartbeat delays with truthful logs. Keep existing typed HTTP failures and valid protocol models.
- **Dependencies / related / risk / validation / owner** PATCH-05 / P1-14, P2-04 / medium, tolerant wire parsing / CP3 invalid and valid responses, usable later frame, heartbeat failures / **PATCH-06**.

#### P1-08 · Give each sub-account login, retry and removal one owner

- **Affected** `C/SessionManager.java` (`startSubSession`, `scheduleSubSessionRetry`, `removeSubSession`, `shutdown`), `C/SubSessionManager.java`, `C/SessionManagerCore.java` (presence scheduling and `refreshSession`), `C/FriendManager.java` (`initAutoFriend`, queue scheduling).
- **Problem and impact** Check-then-put and ID-only removal let late login/retry work consume another attempt's reservation. A void `init()` can return after auth shutdown and still be promoted. The cached login pool is unbounded. A child borrows the primary scheduler, so removal stops neither its queued presence nor friend work. The merged root teardown drains the executors, but a login can complete while shutdown iterates registered children and clears pending entries. Child device-refresh publication logs failure with no owned retry.
- **Fix** Make reservation, completion, retry, durable save and stop conditional on the same account attempt. Use one consistent lock order and bound blocking login concurrency. Give child work cancellable ownership even on a shared scheduler, preserve saved re-auth, and keep the idle packaged shutdown behavior.
- **Dependencies / related / risk / validation / owner** PATCH-01, PATCH-04–07 / P1-09, P1-10 / high, concurrency and storage ownership / CP5 late login, removal and retry, clean restarts, saved/new paths and child teardown / **PATCH-08**.

#### P1-09 · Serialize friend mutations and apply bounded retry policy

- **Affected** `C/FriendManager.java` (`get`, `add`, `remove`, `callInternalProcess`, `internalProcess`, `acceptPendingFriendRequests`, `lastFriendCache`).
- **Problem and impact** Two callers can schedule simultaneous drains and a late result can discard a newer intent. Delay defaults to zero on transient errors and on 429 without a header, and parsing a date-style or malformed `Retry-After` can abort the worker. Polling plus RTA can overlap. A mutable `ArrayList` cache is replaced and changed from different threads. Errors can be treated as authoritative empty friends lists.
- **Fix** Use one owned drain with one current intent per XUID, conditional completion, snapshot cache state, and coalesced requests. Validate status and JSON before committing observations. Honor valid retry hints, apply bounded backoff for transient failures, surface permanent failures without hot-looping, and preserve independent add/remove treatment where verified. Integrate with sub-account cancellation.
- **Dependencies / related / risk / validation / owner** PATCH-08 / P1-10 / high, mutation sequencing / CP5 split add/remove responses, newer intents, repeated 429 and permanent errors, concurrency and stop / **PATCH-09**.

#### P1-10 · Preserve expiry history until all applicable removals finish

- **Affected** `C/SessionManager.java` (`expireFriends`, saved/active sub-account handling), `C/FriendManager.java` (successful add/remove), `C/storage/FileStorageManager.java` (history writes), `C/nethernet/HttpRelaySignaling.java` (`recordJoin`).
- **Problem and impact** Each successful removal clears globally shared last-seen state before other accounts are done. Partial failure or a restart can reinitialize the expiry timer for a still-friended account. Checking only `pendingSubSessions` misses a saved account during its retry delay, when it may be mistaken for an ordinary friend. Queued expiry can also race a fresh sighting. Relay records the offer answer as activity, with no proof a player completed login.
- **Fix** Preserve the cutoff across partial completion, protect every known managed account, and recheck activity at the point where an expiry intent is accepted for sending. Keep validated relayed joins as the documented signal for Standalone. Evaluate authoritative Geyser events separately once actual semantics are confirmed. Record partial failure explicitly and preserve manual friend operations.
- **Dependencies / related / risk / validation / owner** PATCH-08–09 / P2-02 / high, cross-account state / CP5 partial failure/restart, offline managed IDs, fresh activity, duplicates, expiry disabled / **PATCH-10**.

#### P1-11 · Keep webhook failures from interrupting login or friend processing

- **Affected** `C/notifications/BaseNotificationManager.java`, `C/notifications/SlackNotificationManager.java` (`sendNotification`), `C/AuthManager.java` (device callback), `C/configs/CoreConfig.java` (notification templates).
- **Problem and impact** Formatting occurs before the enabled check. A bad format string, bad URI or request-building failure can escape into auth and friend handling. JSON escapes only newlines, HTTP is synchronous and unbounded, a client is allocated for each call, non-2xx is ignored, and failure logging includes the original message with potential device codes.
- **Fix** Gate formatting on enabled state, serialize via Gson, reuse a bounded client and apply explicit connect/request limits, handle non-2xx without leaking code, webhook URI, or raw message, and preserve cancellation. Keep Slack/Discord compatibility and local operator sign-in instructions. Document the sensitivity of enabling device-code forwarding.
- **Dependencies / related / risk / validation / owner** None / P1-02 / medium, template compatibility / CP2 disabled malformed settings, quotes and newlines, sink failure, request deadlines, redacted logs / **PATCH-04**.

#### P1-12 · Make release publishing truthful and panel installs failure-safe

- **Affected** `.github/workflows/release.yml` (`getPreviousBuild`, tag and publish jobs), `build-logic/src/main/kotlin/com.rtm516.mcxboxbroadcast.modrinth-uploading-conventions.gradle.kts`, `build-logic/src/main/kotlin/geyserversions.kt`, `egg-m-c-xbox-broadcast.json` (install script).
- **Problem and impact** Release versions are derived from the latest tag without serializing concurrent release runs. The tag is pushed before later publication steps. Modrinth uses `failSilently` and falls back to a fixed compatibility version when fetching a mutable external catalog fails. The panel installer downloads straight into the configured JAR filename and lacks HTTP-failure checking, allowing an error or failed transfer to replace a working artifact.
- **Fix** Serialize master release runs, select and validate the numeric version and define same-version recovery after a partial publish. Publish compatibility metadata verified for that build and make publishing failures visible. For the panel, validate the filename, download to a temporary file, require a successful artifact fetch, and replace only after validation. Preserve artifact names and release channels.
- **Dependencies / related / risk / validation / owner** None / P2-03, P1-15 / medium, release automation and reinstall / CP6 workflow validation and local installer/retry dry runs / **PATCH-11**.

#### P1-13 · Keep relay negotiation and terminal callbacks tied to their offer

- **Affected** `C/nethernet/HttpRelaySignaling.java` (`dispatchSignalToPipeline`, `flush`, `closeRelay`, `closeTransport`, `PendingOffer`).
- **Problem and impact** Master tracks in-flight HTTP clients and uses idempotent transport cleanup. The pending map still identifies each exchange by its connection ID alone, while sender identity is available in every dispatch. Duplicate or late signals can affect a different offer. The callback removes the active client and checks `closed` before sending, then records activity separately. Shutdown from another thread can intervene between those operations, or between candidate lookup and timer reset. The current dependency runs offer dispatch and timers on a single event loop. Shutdown and HTTP completions cross that boundary.
- **Fix** Bind offers to sender and connection, keep normal dispatch/timer mutation on its owner, and coordinate terminal response, history and cancellation across completion and shutdown. Ensure residual timeout or callback failure disposes the active client, preserve quiet/max gather timing and IPv6 policy, and remove raw SDP from normal diagnostics.
- **Dependencies / related / risk / validation / owner** PATCH-04 / P1-14, P2-06 / high, completion and stop ordering / CP3 interleaved normal offers, replacement, in-flight shutdown and exactly-once completion / **PATCH-05**.

#### P1-14 · Reconcile membership across recovery and commit rollover coherently

- **Affected** `C/SessionManagerCore.java` (`onRtaSessionChanged`, `connectionRestored`, `renewRtaWebsocket`) · `C/SessionManager.java` (`updateNonces`, `writeSession`, `rotateSession`, `closeSession`, `onSessionCreated`) · `C/SubSessionManager.java` (`getSessionId`, `writeSession`).
- **Problem and impact** RTA membership work received during recovery or cooldown is dropped. Periodic writes reuse the local nonce map and do not fetch the missed roster. A failed nonce write also leaves local state marked current, so an unchanged subsequent roster does not retry through the same path. Rotation changes the public ID and clears nonces before the replacement handle is confirmed. A failed child rejoin or old-session close gets only a log, including rate-limited closes.
- **Fix** Coalesce deferred roster work and reconcile after ready/cooldown on the current publication. Track desired versus acknowledged nonce changes. Stage rotation until its handle is confirmed, reconcile partial remote success, share one coherent parent reference, and retry failed child rejoin or old-session close within the existing cooldown and account ownership. Preserve existing rotation threshold, grace, healthy RTA renewal and watchdog.
- **Dependencies / related / risk / validation / owner** PATCH-05 / P1-07, P1-08 / high, partial remote writes / CP3 skipped notification, failed unchanged-roster write, staged rollover, rate-limited close and partial child rejoin / **PATCH-06**.

#### P1-15 · Point hard-fork install and update surfaces at hard-fork artifacts

- **Affected** `egg-m-c-xbox-broadcast.json` (`meta.update_url`, install script), `README.md` (release badge, standalone image and install instructions), `.github/workflows/release.yml` (owner-derived GHCR name and repository guards).
- **Problem and impact** The panel egg under the hard fork still downloads the original repository's JAR and update definition. The README points Docker users at the original publisher while CI derives image ownership from the current repository. Installing through those paths can silently pick up the upstream build and omit the consolidated fixes. Public release/API results did not establish a downloadable hard-fork release.
- **Fix** Align user-facing download and update routes with the actual fork build channels or label availability explicitly. Verify GitHub Release asset and GHCR names before promising them. Keep upstream-owned Modrinth and Manager publication gates intact.
- **Dependencies / related / risk / validation / owner** None / P1-12, P2-03 / medium, deployment channels / CP6 fork-link/install assertions and release dry run / **PATCH-11**.

### P2 · Technical debt and structural improvements

#### P2-01 · Decouple and bound gallery synchronization

- **Affected** `C/GalleryManager.java` (`getImages`, `getImage`, `getImageHash`, `setShowcase`), `C/SessionManagerCore.java` (`createSessionInternal`, `refreshSession`).
- **Problem and impact** Ordinary transport repair now skips gallery work. Initial launch and device-token-triggered publication still synchronize it before the Xbox session write. Gallery can list and download every image, attaches Minecraft authorization to a response-supplied URL, and assumes a byte-backed raster. An invalid image or failed optional media integration can delay or prevent publication.
- **Fix** Run bounded, idempotent optional media sync independently of session readiness. Compare supported image types or verified metadata, restrict credentialed destinations and redirects after checking the service/CDN contract, and avoid rereading known unchanged images. Preserve the no-gallery-work path for transport repair.
- **Dependencies / related / risk / validation / owner** None / P0-02 / medium, service/CDN semantics / CP1 corrupt image and response, request counts, credential destination policy and failed showcase without affecting session / **PATCH-02**.

#### P2-02 · Make SQLite history lifecycle and access explicit

- **Affected** `C/storage/FileStorageManager.java` (`SqlitePlayerHistoryStorage`, `playerHistory`, `subSession`), `C/storage/StorageManager.java`, both launchers' storage ownership.
- **Problem and impact** The root opens a connection with no close path and sub-accounts share it across async work. Each method interpolates the XUID into SQL, and expiry performs a read per friend including friends duplicated across accounts. Repeated restarts retain resources. The indexed primary key already supports lookup.
- **Fix** Close once at root shutdown after work drains, preserve sub-account sharing without closing it from a child, bind XUID parameters, close JDBC objects, and serialize or transact access for consistent expiry. Reuse expiry observations within a sweep. Batch reads and writes only if statement counts and latency justify it on the existing schema.
- **Dependencies / related / risk / validation / owner** PATCH-07–09 / P1-10 / medium, database ownership and timing / CP5 real temporary SQLite with existing schema, restart, preserved rows and baseline statement counts / **PATCH-10**.

#### P2-03 · Check actual shipped dependencies and make the build reproducible

- **Affected** `gradle/libs.versions.toml`, `core/build.gradle.kts`, `bootstrap/geyser/build.gradle.kts`, `build-logic/src/main/kotlin/com.rtm516.mcxboxbroadcast.java-conventions.gradle.kts`, `gradle/wrapper/gradle-wrapper.properties`, both Shadow artifacts and `bootstrap/standalone/src/main/resources/log4j2.xml`.
- **Problem and impact** Repository-wide `mavenLocal()` and changing snapshots allow resolution drift. The wrapper ZIP lacks a pinned checksum, and source compatibility alone does not prevent newer JDK API use in Java 17-targeted modules. Both JARs contain Netty HTTP codec metadata for `4.1.130.Final`, an affected version for the HTTP client response advisory linked below. Cached transport bytecode installs `HttpClientCodec` for the authenticated Xbox WebSocket. Which classes a live Geyser host resolves and whether the advisory can affect normal Broadcaster use remain unverified. The transport uses V13 over verified TLS and uses JDK HTTP for the direct join/status endpoint. Standalone also ships affected versions of Log4j and JLine. Its stock config uses `PatternLayout` and does not configure `SocketAppender` or JLine `HISTORY_IGNORE`. OSV matches for other Netty features, such as server-side request handling, PROXY protocol, SPDY and compression, need reachability checks. The checked Java-WebSocket hostname advisory ends at 1.4.1, below the resolved 1.5.3.
- **Fix** Verify both runtime graphs, JAR contents and host-provided classes against current advisories, update affected libraries with compatible fixes and test each shipped platform. Make local artifacts opt-in, pin the wrapper checksum and resolve changing inputs from known versions where supported, enforce the promised Java API baseline, and document intentional snapshot use.
- **Dependencies / related / risk / validation / owner** None / P1-12, P1-15 / medium, native and hosted runtime compatibility / CP6 runtime dependency insight, advisory reachability, build and classloading / **PATCH-11**. [Netty HTTP client advisory](https://github.com/advisories/GHSA-57rv-r2g8-2cj3) · [Apache Log4j security advisories](https://logging.apache.org/log4j/2.x/security.html) · [JLine advisory](https://github.com/advisories/GHSA-5q95-hrpc-m3w3) · [Java-WebSocket advisory](https://github.com/TooTallNate/Java-WebSocket/security/advisories/GHSA-gw55-jm4h-x339)

#### P2-04 · Redact session and signaling diagnostics by default

- **Affected** `C/RtaWebsocketClient.java` (`onMessage`), `C/SessionManager.java` (`updateNonces`, `dumpSession`), `C/SessionManagerCore.java` (`publishSession`, `updateSessionInternal`, `checkPrivacySettings`), relay and webhook companion log sites.
- **Problem and impact** Debug output includes full RTA frames and per-player nonce values. Session error handling logs raw bodies at normal levels, and a dump can include membership, identifiers and session data that an operator may paste into support channels. Relay offers include SDP details. This review did not inspect real credentials or runtime logs.
- **Fix** Redact credential and join material at the diagnostic boundaries, retain operation/status/cause and useful scope, and make explicitly requested dumps clearly identified and safe to share by default. Retain command names and filenames. PATCH-04 owns notification failures and PATCH-05 owns relay payload logging. PATCH-06 owns Xbox session/RTA diagnostics and dumps.
- **Dependencies / related / risk / validation / owner** PATCH-04–05 / P1-07, P1-13 / medium, operator diagnostics / CP3 synthetic marker redaction and usable support output / **PATCH-06**.

#### P2-05 · Preserve administrator data during config migrations

- **Affected** `C/configs/ConfigLoader.java` (`loadConfig`, versioned transformations, `ExcludePlatform` processor).
- **Problem and impact** On a version change the loader deserializes then writes an entirely fresh root to keep ordering. Unknown keys and existing comments are lost even where a migration does not target them. Its current override order correctly avoids persisting JVM endpoint options.
- **Fix** Preserve the migrated source tree and retained operator notes while applying defaults and platform exclusions only where intended. Keep the transformation versions and intentional old-key removals. Validate effective endpoint overrides separately from the persisted document.
- **Dependencies / related / risk / validation / owner** None / P1-04 / medium, legacy cases / CP4 version 2/7/8/9 and new/empty config, comments and unknown keys, JVM overrides / **PATCH-07**.

#### P2-06 · Verify public relay construction and bootstrap hooks against downstream consumers

- **Affected** `C/nethernet/HttpRelaySignaling.java` (constructor), `C/SessionManagerCore.java` (former protected `setupNetherNet()`, current relay creation and recovery internals), `core/build.gradle.kts` (published Java component).
- **Problem and impact** Comparing `9ffd572` with master confirms the public six-argument relay constructor was replaced by a required disconnect-listener overload and the protected setup hook disappeared. Existing external compiled callers/subclasses could fail linkage or lose their override. The shipped artifacts expose the symbols. External Manager use of them remains unverified.
- **Fix** Confirm downstream and intended support before changing the surface. Preserve a delegating constructor if compatibility is required, and document a supported migration for downstream overrides or carry a small safe bridge where feasible. Internal recovery and tests should keep a single ownership path.
- **Dependencies / related / risk / validation / owner** None / P1-13 / medium, external API contract / CP3 compare class signatures and compile a representative external-style consumer where supported / **PATCH-05**.

### P3 · Cleanup and polish

#### P3-01 · Remove unreferenced catalog entries and outdated guidance

- **Affected** `gradle/libs.versions.toml` (`configurate-core` alias and version), `C/models/ws/MessageType.java` (commented enum), `C/configs/CoreConfig.java` (`FriendSyncConfig.updateInterval` comment), `README.md` (Standalone installation).
- **Problem and impact** No tracked build logic references the catalog alias. Actual Configurate dependency remains transitive through the interface/YAML modules. The enum has an obsolete commented duplicate, and the friend-sync setting and Standalone startup instructions describe the wrong operation or product.
- **Fix** Remove the alias and its unused version key, remove the commented enum and fix both descriptions. Check Gradle catalog consumers and preserve enum values and Configurate resolution. Avoid changing wire fields or public API.
- **Dependencies / related / risk / validation / owner** PATCH-06, PATCH-07, PATCH-11 for overlapping files / no functional dependency / low / CP6 search references, inspect dependency resolution and build / **PATCH-12**.

## 3. Quick Wins

PATCH-12 batches P3-01 only. Remove the unreferenced Configurate catalog alias/version and outdated enum comment, then correct the friend interval and Standalone installation descriptions. One reference scan, resolved Configurate graph comparison and build cover the batch. Function-specific cleanup travels with the owning patch in §4.

## 4. Redundancy Removal & Code Cleanup

### Confirmed and scheduled

Paths use the exact package roots defined in §1. All rows explicitly appear in the owning prompt as a deletion or simplification. The owner validates the surrounding behavior before removing its old path.

| Path and symbol | Removal or simplification and benefit | Finding → patch | Verification before removal and after replacement |
|---|---|---|---|
| `C/storage/FileStorageManager.java` `write`, `cleanup` | Replace direct JSON overwrite and blanket preorder `File.delete` with one safe write path and ownership-aware cleanup. Fewer partial states and reported failures. | P0-01, P1-01 → PATCH-01 | Check main/child call sites and current filenames. Confirm legacy accounts work and unrelated files survive. |
| `C/GalleryManager.java` `setShowcase`, `deleteImage` · `C/SessionManagerCore.java` `createSessionInternal` | Remove the delete-every-other-image loop and now-unused delete helper if safe ownership-based retirement is unnecessary. Remove gallery I/O from initial and device-refresh publication and exhaustive rereads where verified. Reduce destructive I/O and reconnect time. | P0-02, P2-01 → PATCH-02 | Inspect featured behavior, retained media and image idempotence. Compare list/download requests. |
| `C/AuthManager.java` `initialise`, `getManager` · `C/SessionManagerCore.java` `init` | Remove duplicate immediate token refresh and the unused `BedrockAuthManager manager` local. Install cache/device listeners once and preserve auth call side effects. | P1-02 → PATCH-04 | Count auth calls and callback registrations with migrated and cached data. |
| `C/notifications/SlackNotificationManager.java` `sendNotification` | Delete hand-built JSON and per-send client construction. One checked serialization and bounded HTTP path. | P1-11 → PATCH-04 | Validate Slack-format JSON, default/custom templates and disabled behavior. |
| `C/nethernet/HttpRelaySignaling.java` `flush`, `closeTransport`, `closeRelay` | Route terminal notifications through one owned transition and remove raw SDP output. Reuse active-relay and transport cleanup. | P1-13 → PATCH-05 | Scoped relay tests, payload redaction and packaged idle/in-flight teardown. |
| `C/SessionManager.java` `rotateSession`, `onSessionCreated`, `updateNonces` · `C/RtaWebsocketClient.java` `onMessage` | Consolidate duplicate sub-account republishing behind a confirmed parent publication and remove raw nonce/frame dumps. | P1-07, P1-14, P2-04 → PATCH-06 | Test success, partial rejoin, restart and unchanged membership after failed write. Verify redacted dumps. |
| `G/MCXboxBroadcastExtension.java` and `S/StandaloneMain.java` explicit port parsing and startup entry points · `C/configs/ConfigLoader.java` fresh-root migration write | Keep post-auth gamertag fallback, consolidate configured port parsing, and persist the migrated tree directly when compatible with platform defaults and exclusions. | P1-04, P2-05 → PATCH-07 | Both launchers, normal and blank server details, legacy migration fixtures, no persisted JVM overrides. |
| `C/SessionManager.java` `pendingSubSessions`, `subSessionManagers`, retry/removal/shutdown | Replace independently scheduled, ID-only transitions with one ownership decision per account. Keep existing status semantics and cancellation. | P1-08 → PATCH-08 | Race tests and remove/re-add with a late old login and in-flight task. |
| `C/FriendManager.java` `toAdd`, `toRemove`, `callInternalProcess` | Collapse competing intents and drain submission paths under one account owner. Remove in-place shared list edits. | P1-09 → PATCH-09 | Retry, active command, guest filter and friend-cache consistency tests. |
| `C/FriendManager.java` remove success history clear · `C/SessionManager.java` `expireFriends` · `C/storage/FileStorageManager.java` SQLite statements | Move shared history clearing to the component that can verify complete removal. Eliminate repeat observations of the same XUID in a sweep. Replace duplicate string-built statements with bound queries. | P1-10, P2-02 → PATCH-10 | Temporary SQLite persistence and statement counts. Check manual unfriend/re-add and partial expiry/restart. |
| `build-logic/src/main/kotlin/geyserversions.kt` `GeyserMinecraftVersion.obtain`, Modrinth convention | Remove the fixed compatibility fallback. If version metadata comes from verified build inputs, remove the redundant raw-catalog fetch and unused value source. | P1-12 → PATCH-11 | Verify the selected Geyser build's supported Minecraft Java version and exercise release with networking disabled. |
| `gradle/libs.versions.toml` `libraries.configurate-core`, `versions.configurate-core` · `C/models/ws/MessageType.java` commented enum · `C/configs/CoreConfig.java` `FriendSyncConfig.updateInterval` · `README.md` Standalone step 3 | Remove two unused catalog entries and the commented enum, correct two descriptions. Shrinks misleading config and maintenance surface. | P3-01 → PATCH-12 | Tracked build-reference scan, dependency graph comparison, Gradle build. |

### Suspected or deferred candidates

| Path and symbol | Evidence, prerequisite and disposition |
|---|---|
| `C/AuthManager.java#getPlayfabSessionTicket`, `C/Logger.java#getStackTrace`, `C/SessionInfo.java#copy`, `C/notifications/EmptyNotificationManager.java`, the no-argument dump getters in `C/storage/StorageManager.java`, and `C/ExpandedSessionInfo.java` `rakNetGUID` accessors, device ID and their backing fields | No tracked internal consumer found for these entry points. The JAR exposes them and a separate Manager consumes the core. Defer deletion until downstream usage and intended compatibility are established. Keep the `rakNetGUID` wire field in `C/models/session/SessionCustomProperties.java` independent of the Java accessor question. Public/protected seams in `SessionManagerCore` carry the same check. |
| `C/models/friend/PeopleResponse.java`, `C/models/friend/FriendStatusResponse.java`, `C/models/session/CreateSessionResponse.java`, `C/DateConverter.java`, `C/InstantConverter.java` | Several response fields are unread by current callers, but types are public and Gson reflects them. Defer DTO pruning unless compatibility is verified and response parsing is measured as a material cost. Preserve date adapters and wire casing. |
| `C/configs/ConfigLoader.java` empty version steps and `ExcludePlatform` · `C/SessionInfo.java` count adjustments · `C/configs/CoreConfig.java` `configFallback`, `hideOldSessions`, `allowIpv6` | Existing migration, configuration and Bedrock compatibility contracts. Keep and test relevant behavior. Optional fallback serves configured deployments. Only reconsider count coercion with evidence from supported Bedrock clients. |
| `C/SessionManager.java` periodic `writeSession` and `C/SessionManagerCore.java` presence heartbeat | There is possible egress reduction for unchanged publications, but periodic updates have recovery and service-liveness semantics. Keep until service behavior and a measured run show they can safely be suppressed. CP3 supplies the baseline. |
| `bootstrap/standalone/Dockerfile` JDK image, `libstdc++6`, `/tmp` permissions · `build-logic/src/main/kotlin/com.rtm516.mcxboxbroadcast.shadow-conventions.gradle.kts` native exclusions · `core/build.gradle.kts` dependency scopes and shared Maven publication convention | Linux native loading, JLine and external consumers can depend on these. PATCH-11 verifies packaging and dependency ownership. Defer native/DSL size-only cleanup and Docker base changes until the supported build and container matrix supplies evidence. The broad `/tmp` permission change warrants deployment-isolation review before altering native extraction behavior. |
| `C/SessionManagerCore.java` 5 s friendship wait · `C/SessionManager.java` separate login executor · `C/FriendManager.java` legacy People service handling | Wait is a coarse synchronization point, and login executor isolates blocking device auth. PATCH-08 controls their lifecycle and concurrency. Preserve the wait where necessary until the Xbox service supplies a dependable friendship-ready signal. Preserve the known terminal friend codes and guest exclusion. |

## 5. Shared Testing Infrastructure & Reusable Test Harnesses

Reuse the existing JUnit Jupiter 5.14.2 suites and Gradle `build`. `core/src/test/java` includes `SessionLifecycleTest` with a deterministic scheduler and fake relay/accounts, `SessionRateLimitExceptionTest`, loopback `PingUtilTest` and temp-directory `ConfigLoaderTest`. `bootstrap/geyser/src/test/java` checks the actual Shadow JAR via `GeyserAuthPackagingTest` and `GeyserRelayShutdownPackagingTest`. Standalone uses the same core.

Use JUnit's `@TempDir` for cache/SQLite tests, extract the existing scripted HTTP or scheduler setup only when two suites need it, and keep helpers under the owning module. New cases must run without ignored local probe directories. CP3 reuses lifecycle tests, CP4 extends config and endpoint tests, and CP5 reuses scheduling and storage seams. Existing test infrastructure is sufficient. TEST-02 is a dedicated integrated validation run.

## 6. Dependency Analysis & Patch Grouping

- PATCH-01 and PATCH-02 address the critical local-file and remote-media boundaries independently. PATCH-04 follows atomic storage so auth retries and invalid-grant handling can be exercised without risking cached accounts.
- Master already contains the packaging and recovery work. PATCH-05 owns relay identity, terminal callbacks and compatibility. PATCH-06 owns the Xbox response and publication boundary. The existing coordinator provides lifecycle and cooldown semantics for both.
- PATCH-07 uses typed auth and stabilized transport and publication to own launcher startup, restart, endpoint validation and migration. PATCH-08 gives child tasks an owner using the storage and launcher contracts. PATCH-09 then updates the friend queue, and PATCH-10 owns shared expiry and SQLite using observed account mutation outcomes.
- PATCH-11 can start independently in an isolated checkout. Release and install sources belong together because they determine which build the user receives. PATCH-12 follows edits to shared files. TEST-02 validates the combined behavior and artifacts once.

## 7. Preferred Implementation Run Order

Each prompt is self-contained and defaults to one implementing agent. Parallel patches can use isolated checkouts. Existing tests and packaging on `master` are the baseline. Prior IDs remain where work is outstanding.

| Run Order | Patch ID | Patch Title | Included Finding IDs | Prerequisites | Complexity | Regression Risk | Recommended Model | Reasoning Effort | Execution Mode |
|---:|---|---|---|---|---|---|---|---|---|
| 1 | PATCH-01 | Protect sub-account files and persistence | P0-01, P1-01 | None | Medium | Medium | GPT6.2 Sol | High | Parallel with PATCH-02/11, CP1 |
| 2 | PATCH-02 | Preserve media and bound showcase sync | P0-02, P2-01 | None | Medium | Medium | GPT6.2 Sol | Medium | Parallel with PATCH-01/11, CP1 |
| 3 | PATCH-04 | Stabilize authentication and notifications | P1-02, P1-11 | PATCH-01 | High | High | GPT6.2 Sol | High | Sequential, CP2 |
| 4 | PATCH-05 | Own relay negotiations and verify transport compatibility | P1-13, P2-06 | PATCH-04 | Medium | High | GPT6.2 Sol | High | Sequential, CP3 |
| 5 | PATCH-06 | Validate Xbox responses and reconcile publication | P1-07, P1-14, P2-04 | PATCH-05 | High | High | GPT6.2 Sol | High | Sequential, CP3 |
| 6 | PATCH-07 | Own bootstrap lifecycle and config migration | P1-04, P2-05 | PATCH-04–06 | High | High | GPT6.2 Sol | High | Sequential, CP4 |
| 7 | PATCH-08 | Own sub-account operations by generation | P1-08 | PATCH-01, PATCH-04–07 | High | High | GPT6.2 Sol | High | Sequential, CP5 |
| 8 | PATCH-09 | Serialize friend operations and backoff | P1-09 | PATCH-08 | Medium | High | GPT6.2 Sol | High | Sequential, CP5 |
| 9 | PATCH-10 | Keep expiry and SQLite history consistent | P1-10, P2-02 | PATCH-07–09 | High | High | GPT6.2 Sol | High | Sequential, CP5 |
| 10 | PATCH-11 | Align fork distribution and harden release and build inputs | P1-12, P1-15, P2-03 | None | Medium | Medium | GPT6.2 Sol | High | Parallel with PATCH-01–10, CP6 after integration |
| 11 | PATCH-12 | Remove catalog and documentation leftovers | P3-01 | PATCH-06, PATCH-07, PATCH-11 | Low | Low | GPT6.2 Sol | Low | Sequential, CP6 |
| 12 | TEST-02 | Run integrated release-candidate validation | All affected behaviors | All listed implementation patches | Medium | Medium | GPT6.2 Sol | Medium | Final integrated gate, CP7 |

### 1. PATCH-01 — Protect sub-account files and persistence

**Scope and grouping** `FileStorageManager`, `StorageManager` if necessary, and `SessionManager` list/durable remove paths. They form one filesystem and persistence boundary. **Prerequisite and validation** Tracked JUnit, temporary-directory and failing-storage tests, CP1.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Safe path resolution and failure ordering must preserve existing accounts and primary data.

```text
In MCXboxLiveBroadcaster, verify :core JUnit runs and inspect FileStorageManager.subSession/cleanup/write, StorageManager, and SessionManager.startSubSession/savedSubSessions/updateSavedSubSessions/removeSubSession/deleteSubSessionCache. Sub-account IDs from both admin command surfaces and the saved JSON list can reach destructive file operations without a storage boundary. Validate IDs on entry/loading and enforce an account-owned path in storage, including platform aliases and link/reparse handling. Preserve valid existing account paths. Restrict deletion to owned artifacts, surface failures, and remove empty account directories safely. Replace direct JSON writes with same-directory atomic replacement where supported and preserve prior files on failure. Distinguish an absent list from a failed or invalid read, including JSON null. Propagate save failure so removal success and cache deletion follow durable ID removal. Keep old filenames and intentional auth-cache clearing semantics. Scope this patch to filesystem and persistence; keep login scheduling behavior. Use isolated temp fixtures to assert valid legacy accounts work, invalid references are rejected, unrelated sentinel files survive, a failed replacement preserves prior bytes and storage failures never report successful removal. Run :core:test, build and git diff --check. Default to one agent. Report Changed Files & Improvements with one line per file/group, Validation with tests/build PASS, FAIL or NOT RUN and details, and Skipped, Failed, or Deviated if applicable. Use at most 100–200 words and omit diffs and full logs.
```

### 2. PATCH-02 — Preserve media and bound showcase sync

**Scope and grouping** `GalleryManager`, image models if necessary, the showcase call in `SessionManagerCore`, and the Custom Image docs. Combine deletion safety and I/O because both depend on the same service results. **Prerequisite and validation** Tracked JUnit, a scripted loopback or fake HTTP fixture, CP1.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** This is one optional integration with testable media and request boundaries.

```text
In MCXboxLiveBroadcaster with :core JUnit enabled, inspect GalleryManager.setShowcase/getImages/getImage/getImageHash/uploadImage/deleteImage and the initializeShowcase path in SessionManagerCore.createSessionInternal and refreshSession. Remove the bulk delete loop and remove deleteImage if no verified Broadcaster-owned retirement is required. Keep the screenshot.jpg feature and featured-item behavior. Verify the gallery contract before selecting a separate feature operation or assuming upload flags and image URLs. Preserve other media on match, upload, partial failure and unsupported responses. Make optional sync independent of session readiness with bounded fetch/decode and retries. Preserve the existing skip during ordinary transport repair. Avoid rereading unchanged images where verified metadata or scoped state can establish identity. Compare supported image types without a DataBufferByte assumption. Send Minecraft credentials only to approved HTTPS destinations and control redirects, after checking the service/CDN contract. Update the Custom Image documentation to state the actual outcome. Reuse small JUnit fixtures for a multi-image gallery, invalid image/response, failed update, credential destination policy, and ordinary repeat sync request counts. Verify an image failure still permits the broadcast. Run :core:test, build and git diff --check. Default to one agent. Report Changed Files & Improvements, Validation (tests/build PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated if applicable. Use one line per file/group and at most 100–200 words, with no diffs or full logs.
```

### 3. PATCH-04 — Stabilize authentication and notifications

**Scope and grouping** `AuthManager`, auth-facing `SessionManagerCore` paths, webhook managers and template documentation. Device-code notification is a failure boundary within login. **Prerequisite and validation** Atomic file storage and extension HTTP packaging, CP2.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** In-flight auth, cache migration, refresh callbacks and stop behavior have to agree.

```text
In MCXboxLiveBroadcaster, verify FileStorageManager already preserves prior JSON on failed commits, JUnit runs, and Geyser auth packaging is available for combined smoke tests. Inspect AuthManager.initialise/getManager/refreshTokens/saveToCache/device listeners, SessionManagerCore.init and token accessors, and BaseNotificationManager/SlackNotificationManager. Make per-account initialization single-owner and expose readiness only after auth succeeds. Propagate typed cancellation, age-verification and authentication failures with causes. Keep v4 migration, a single invalid-grant re-login and existing persisted data on transient errors. Remove duplicate immediate refresh and the unused BedrockAuthManager local in SessionManagerCore.init while preserving the auth call. Reuse merged per-operation credential lookup and register one cache/device listener per generation. For webhooks, gate template formatting on enabled state, replace manual JSON with Gson and per-send HTTP client construction with one bounded client, handle bad format/URI, deadlines, HTTP status and interruption so notifications cannot derail auth or friend operations. Redact device codes and webhook credentials from webhook failure diagnostics and retain private local sign-in instructions. Preserve Slack/Discord compatible templates and document device-code forwarding sensitivity. Cover cached, migrated and initial auth, cancellation, duplicate calls/listeners, transient failure, JSON encoding and disabled/broken webhooks with JUnit fixtures. Run :core:test, build both artifacts and git diff --check. Default to one agent. Report Changed Files & Improvements, Validation with PASS, FAIL or NOT RUN and relevant details, and Skipped, Failed, or Deviated if applicable, in 100–200 words or fewer without full logs or diffs.
```

### 4. PATCH-05 — Own relay negotiations and verify transport compatibility

**Scope, prerequisites and validation** HttpRelaySignaling and test seams. Stable auth callbacks and credentials precede the change. Reuse SessionLifecycleTest and the packaged idle shutdown test, CP3.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Terminal callbacks cross the relay owner and asynchronous HTTP work.

```text
In MCXboxLiveBroadcaster, verify the existing recovery coordinator, targeted NetherNet repair, 90-minute RTA renewal, idle packaged teardown and the prerequisite's single-owner auth callbacks. Inspect HttpRelaySignaling.dispatchSignalToPipeline/flush/closeRelay/closeTransport/PendingOffer and its construction in SessionManagerCore. Tie negotiation state to sender and connection. Keep offer mutation on its event loop and coordinate cancellation, response and history across HTTP completions and shutdown. Reuse active-relay tracking, dispose each client once after failure/timeout/cancellation, and remove raw SDP output and duplicate terminal cleanup. Preserve candidate timers, IPv6 policy and meaningful diagnostics. Compare the public relay constructor and former protected setupNetherNet hook against the published API and known consumers. Preserve a delegating constructor or provide a supported migration as appropriate. There should be one internal recovery path. Extend existing tests for interleaved normal offers, late completion, active-stop and idle classloading. Check public class signatures and run a representative downstream compile where applicable. Run :core:test, :bootstrap-geyser:test, build, and git diff --check. Default to one agent. Report up to 100–200 words with these headings. Changed Files & Improvements gives one short line per file or related group. Validation reports tests/build as PASS, FAIL or NOT RUN, with relevant failure details. Skipped, Failed, or Deviated identifies any exceptions and why, and is omitted when there are none. Omit diffs and full logs.
```

### 5. PATCH-06 — Validate Xbox responses and reconcile publication

**Scope, prerequisites and validation** Membership, RTA, publication, presence and diagnostics. Relay ownership and existing typed rate-limit behavior precede the change. Extend current lifecycle fixtures, CP3.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Partial Xbox API success and missed events need reconciliation of publication and nonce state.

```text
In MCXboxLiveBroadcaster, verify the merged recovery/renewal coordinator, typed Retry-After handling and owned relay work. Inspect SessionManagerCore.publishSession/onRtaSessionChanged/connectionRestored/renewRtaWebsocket/socialSummary/updatePresence, SessionManager.writeSession/updateNonces/rotateSession/closeSession/onSessionCreated/dumpSession, SubSessionManager.writeSession and RtaWebsocketClient.onMessage. Keep status-first handle parsing and reject unusable IDs. Validate membership payloads and RTA frame shape/sequence/status, show unavailable friend counts and keep presence delays positive and logging truthful. Coalesce membership notifications skipped during cooldown and repair, and fetch the current roster when ready. Track nonce writes through acknowledgement, including an unchanged roster after failure. Stage the replacement ID/handle before exposing a coherent parent reference, reconcile partial success and retry failed child rejoin and old-session close under existing cooldowns. Consolidate duplicate rejoin code. Preserve the 28-member rollover, 30-second grace, healthy RTA renewal and watchdog. Redact raw frames, nonces and private response data in logs and shareable dumps while preserving the command and filenames. Extend tracked tests for skipped membership, unchanged roster retry, malformed and subsequent good frames, partial publication and redaction. Run :core:test, build and git diff --check. Default to one agent. Report up to 100–200 words with these headings. Changed Files & Improvements gives one short line per file or related group. Validation reports tests/build as PASS, FAIL or NOT RUN, with relevant failure details. Skipped, Failed, or Deviated identifies any exceptions and why, and is omitted when there are none. Omit diffs and full logs.
```

### 6. PATCH-07 — Own bootstrap lifecycle and config migration

**Scope, prerequisites and validation** Both launchers, console, ConfigLoader, CoreConfig and session metadata. Typed auth, current relay ownership and coherent publication precede the change. Extend ConfigLoaderTest and PingUtilTest, CP4.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Both entry points must own startup and shutdown with consistent configuration precedence.

```text
In MCXboxLiveBroadcaster, verify typed auth readiness, single recovery ownership, scoped relay teardown and coherent parent publication. Inspect MCXboxBroadcastExtension.onPostInitialize/onBedrockPing/restart/createSession/tick/onShutdown, StandaloneMain.main/restart/createSession/updateSessionInfo, StandaloneLoggerImpl.runCommand, ConfigLoader, CoreConfig and PingUtil. Preserve the merged Geyser TCP auto-port, startup diagnostics, concise timeout logging, authenticated blank-MOTD fallback and standalone last-known/configured status behavior. Consolidate explicit port validation before auth and preserve JVM precedence. Bind async startup, probes, metadata snapshots, updates and stop to their manager generation. Retry appropriate transient initial transport/publication failures under existing cooldowns and give explicit terminal auth/config feedback. Log success only for real writes, make console commands safe before readiness and close partial/replaced generations. Keep command names and protections and add explicit standalone stop. Preserve comments and unowned keys during config migration, retain intentional transforms/platform defaults and keep JVM overrides out of saved files. Extend tracked config/loopback fixtures for legacy expiry, invalid and custom ports, separate TCP/UDP, cancellation, stale callbacks and skipped writes. Run relevant tests, build and git diff --check, and report platform smoke status separately. Default to one agent. Report up to 100–200 words with these headings. Changed Files & Improvements gives one short line per file or related group. Validation reports tests/build as PASS, FAIL or NOT RUN, with relevant failure details. Skipped, Failed, or Deviated identifies any exceptions and why, and is omitted when there are none. Omit diffs and full logs.
```

### 7. PATCH-08 — Own sub-account operations by generation

**Scope and grouping** Account maps, login/retry/removal, per-account presence/friend scheduling and teardown. Account attempts and their async side effects share a cancellation boundary. **Prerequisite and validation** Safe durable filesystem state, auth and bootstrap/session generation behavior, CP5.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Correctness depends on ownership through cancellation, saved state and late completion.

```text
In MCXboxLiveBroadcaster, verify the storage boundary and atomic saved IDs, explicit auth readiness, consistent published parent reference and launcher restart/stop behavior. Inspect SessionManager.startSubSession/scheduleSubSessionRetry/removeSubSession/shutdown, SubSessionManager, SessionManagerCore presence scheduling and FriendManager.initAutoFriend/internal job entry. Replace ID-only check/put/remove transitions with an atomic reservation and per-attempt identity. Ensure visibility requires an initialized child and any required durable save. Serialize persistence transitions without opposite lock ordering, bound blocking login concurrency, and preserve saved account re-login and normal console UX. Shutdown and remove must cancel an account's presence, friend poll/mutation, retry and login work without shutting down the shared executor for live accounts. Stale work must not promote, remove or clean a newer account. Retain cleanup of genuinely abandoned new caches, and reuse the same cleanup path for init failure and stop. Keep the merged idle-safe shutdown behavior and packaged regression test. Use tracked JUnit with controlled completion/barriers and existing executor substitutes to assert duplicate add, remove/re-add with old completion, saved retry/removal, cancelled login and idle/in-flight shutdown. Preserve friend retry policy for its own focused change. Run tests, both builds and git diff --check. Default to one agent. Summarize Changed Files & Improvements, Validation (PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated if applicable in at most 100–200 words. Give one line per file/group and omit full logs/diffs.
```

### 8. PATCH-09 — Serialize friend operations and backoff

**Scope and grouping** `FriendManager`, relevant People response handling and retry helper reuse. One scheduler owner governs intent, status and cache. **Prerequisite and validation** Per-account cancellable task ownership and tracked JUnit, CP5.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** New intents must survive old in-flight results, transient failures and account shutdown.

```text
In MCXboxLiveBroadcaster, verify child accounts and their friend tasks already have cancellable generation ownership and JUnit runs. Inspect FriendManager.get/add/addIfRequired/remove/callInternalProcess/internalProcess/acceptPendingFriendRequests/lastFriendCache and People DTOs. Consolidate competing toAdd/toRemove mutations into one current intent per XUID and run one serialized drain. Coalesce polling and RTA triggers. Commit only valid success responses and a stable cache snapshot. Propagate unavailable reads instead of publishing empty authority. A late result must leave a newer intent intact. Reuse Retry-After parsing where compatible, support delay/date/missing headers, and bound transient retries. Distinguish permanent errors and preserve the known People terminal outcomes, guest exclusion, restriction notification and initial invite. Keep independent add/remove limits where the contract or test proves it and preserve child cancellation. Replace shared in-place list edits and duplicate drain scheduling. Avoid pruning public DTO fields. Add deterministic mock or loopback cases for concurrent triggers, failed reads, reversed intents, permanent errors, repeated 429, expiry-initiated removal, terminal outcomes and stop. Leave shared-history completion policy to expiry work. Run :core:test, build and git diff --check. Default to one agent. Report Changed Files & Improvements, Validation with PASS, FAIL or NOT RUN and details, and Skipped, Failed, or Deviated if applicable in up to 100–200 words, with no full logs/diffs.
```

### 9. PATCH-10 — Keep expiry and SQLite history consistent

**Scope and grouping** Expiry coordination, hook points in the friend drain, relay activity and root SQLite ownership. They share timestamp meaning and lifetime. **Prerequisite and validation** Launcher lifecycle, sub-account state and friend intent outcomes, CP5.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Partial cross-account removal and shared history must survive restart while live activity can still supersede expiry.

```text
In MCXboxLiveBroadcaster, verify launcher generations close, the sub-account registry tracks desired/saved accounts across retries, and FriendManager reports serialized mutation outcomes and supports owned cancellation. Inspect SessionManager.expireFriends, FriendManager history writes and removal, HttpRelaySignaling.recordJoin, StorageManager and FileStorageManager.SqlitePlayerHistoryStorage. Keep history across partial expiry removals and restart, protect all managed accounts including saved accounts pending retry, and allow newer activity to supersede queued expiry before a destructive request is sent. Move global clear out of per-account success. Clear only when the group outcome is known and preserve intentional re-add/manual removal semantics. Document validated relay as the standalone activity signal. Use prepared statements for each XUID query, close JDBC resources, coordinate shared access and close the real root database exactly once after owned work drains. Child close must leave the shared history usable. Preserve schema, filenames and existing rows. Measure statement counts and duration on a representative multi-account fixture before changing queries. Deduplicate per-XUID observations per sweep, and batch only if measured results justify it. Add real temporary SQLite and controlled queue tests for partial removal/restart, inactive managed accounts, fresh activity just before expiry, manual operations, repeated close and existing DB reads. Run targeted tests, build and git diff --check. Default to one agent. Summarize Changed Files & Improvements, Validation (PASS, FAIL or NOT RUN with relevant details), and Skipped, Failed, or Deviated when applicable in at most 100–200 words. Omit diffs/full logs.
```

### 10. PATCH-11 — Align fork distribution and harden release and build inputs

**Scope, prerequisites and validation** Gradle inputs, artifact ownership, release workflows, Modrinth metadata, README and panel egg. Reuse existing packaged checks and offline installer/release fixtures, CP6.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Distribution URLs, binary provenance and the release retry path need to agree.

```text
In MCXboxLiveBroadcaster, verify both tracked suites and the Geyser auth artifact checks. Inspect release.yml, manager.yml, the Modrinth/Geyser-version build logic, wrapper, Java conventions, both JARs, README and egg-m-c-xbox-broadcast.json. The panel update URL and JAR download and the README's Docker instructions still use upstream channels. Align them with verified hard-fork release and GHCR channels or clearly label availability. Preserve upstream-only publication gates. Serialize master releases, validate numeric tags and provide same-version recovery after partial publication. Surface publishing failures and replace fixed compatibility fallback with verified metadata, removing the remote fetch if redundant. Validate the panel filename, HTTP success and JAR before replacing a working artifact. Check whole runtime and shipped/host dependency ownership, especially Netty HTTP codec 4.1.130.Final (GHSA-57rv-r2g8-2cj3), stock Log4j, JLine, SQLite and Geyser decoder isolation. Use compatible remediation. Make Maven local opt-in, verify the wrapper checksum, enforce Java API targets, and document required snapshots and native choices. Check Docker temporary directory behavior using native smoke tests before changing it. Run tests, build, dependency insight, git diff --check, workflow lint and local install/release failure paths without any publishing, tags or dispatch. Default to one agent. Report up to 100–200 words with these headings. Changed Files & Improvements gives one short line per file or related group. Validation reports tests/build as PASS, FAIL or NOT RUN, with relevant failure details. Skipped, Failed, or Deviated identifies any exceptions and why, and is omitted when there are none. Omit diffs and full logs.
```

### 11. PATCH-12 — Remove catalog and documentation leftovers

**Scope and grouping** Catalog declarations, one stale enum comment, one config comment and one README line. One build covers the batch. **Prerequisite and validation** Integrated edits in those files and resolved Configurate graph baseline, CP6.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Low

**Rationale:** The work consists of a reference check and four localized cleanups.

```text
In MCXboxLiveBroadcaster, inspect gradle/libs.versions.toml and all tracked Gradle scripts on the current branch. Verify the resolved Configurate graph before removing the unused libraries.configurate-core alias and versions.configurate-core key. Keep the Configurate modules still selected transitively and the interface annotation processor. In core's models/ws/MessageType.java remove obsolete commented enum entries while preserving live wire values. In CoreConfig.FriendSyncConfig.updateInterval describe friend polling, and in README.md Standalone install step 3 refer to the standalone process. Verify the recent response/config/release changes are already integrated before editing overlapping files. Keep scope limited to these cleanup items. Run build, git diff --check, the tracked tests and the same Configurate dependency insight after the edit. Default to one agent. Report Changed Files & Improvements, Validation (tests/build PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated if applicable. Give one line per file/group, at most 100–200 words, no diffs or full logs.
```

### 12. TEST-02 — Run integrated release-candidate validation

**Scope and grouping** Both shipped JARs, test reports, older persistent data, platform startup/stop, publication dry runs and real-client checks where available. Run interacting regressions once on the candidate. **Prerequisite and validation** All listed implementation patches and the CP1–6 focused checks, CP7.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** Most checks have deterministic fixtures and established manual acceptance criteria.

```text
Validate the integrated MCXboxLiveBroadcaster release candidate. Confirm the checkout has atomic contained storage, safe media sync, isolated Geyser auth, owned relay and membership work, and a single-owner friend queue, robust Xbox responses/rotation, generation-safe launchers/sub-accounts, scoped history ownership, validated release inputs and tracked Gradle tests. Build clean with the repository toolchains, run all tests and git diff --check, inspect both Shadow artifacts and resolved runtime graphs, lint release workflow, confirm fork distribution URLs and dry-run the installer without publishing or tagging. Reuse existing tracked tests and packaged checks for cached/migrated/failed login, optional webhook and image paths, config migrations, sub-account cancel and re-add, rate limits, expiry partial failures/restart and preserved SQLite rows. With available authorized test accounts and servers, verify Standalone and supported Geyser setup, auto/custom TCP port and separate UDP listener, presence and discovery, real Bedrock join, controlled local signaling failure/recovery, 90-minute RTA behavior via tracked accelerated cases and live observation if feasible, rotation grace and child rejoin. Check process shutdown/restart and files on Windows and supported Linux/native targets where available. Use synthetic or disposable data, and record each platform and live check as passed, failed or unverified with reasons. Investigate failures within the changed behaviors and report them for the owner. Keep unrelated review or edits outside this run. Default to one agent. Report Changed Files & Improvements (state if validation-only), Validation (tests/build PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated if applicable in 100–200 words or fewer. Omit diffs and full logs.
```

## 8. Testing & Validation Checkpoints

Run the patch's targeted tests, then Gradle `build` and `git diff --check`. Use Gradle 9.2.1 through the wrapper, JDK 21 for the build and JDK 17 for build logic. The reviewed master starts with 27 passing tests. Use the same sanitized fixtures when comparing before and after. Group live administrator and end-user verification at CP4, CP5 and CP7. Record build, fixture, artifact and live results separately.

| Checkpoint and timing | Method and setup | Steps and expected result | Block the dependent step if |
|---|---|---|---|
| **CP1** after PATCH-01/02 | Unit/regression. Temporary files and scripted gallery. Disposable media account only for live verification. | Load valid legacy cache and account JSON, run a failed-save fixture, restart, and verify prior data and unrelated files. Exercise current image, multiple unrelated images, failed upload or invalid result. Compare listed/downloaded requests with the same five-image fixture across initial launch, repeated sync, device refresh and ordinary transport repair. The broadcast remains available after image failure. | Unrelated local or remote files change, save failure appears successful, or optional media still gates publication. |
| **CP2** after PATCH-04 | Core fixtures, actual extension JAR and local webhook. | Run existing decoder and class-ownership test. Exercise v4, cached and fresh sign-in, invalid grants, cancelled and verification-required flows, duplicate access/listeners, disabled templates, bad JSON/URI, slow sink and non-2xx. Expect a typed auth outcome and bounded, redacted notification failures. | An existing valid cache is lost on transient failure, notifications can break login/friend processing, callbacks duplicate or packaged login isolation regresses. |
| **CP3** after PATCH-05/06 | Core deterministic lifecycle, normal local relay and scripted MPSD responses, packaged Geyser shutdown and API signature check. | Preserve the existing targeted recovery, TURN/readiness, rate-limit and 90-minute renewal tests. Count relay actions across overlapping offers and stop, check token/nonce markers in sanitized outputs, then test missing event during cooldown, unchanged roster after failed write, malformed/valid sequence, staged 28-member rollover, 30-second grace, partial rejoin and retry of a rate-limited old close. Compile a representative external-style relay consumer if compatibility is required. | Stale work sends or updates history after stop, healthy RTA is churned, deferred membership disappears, a bad response corrupts state or a supported downstream contract breaks. |
| **CP4** after PATCH-07 | Extend config and loopback tests, then administrator smoke on supported Geyser and Standalone when available. | Preserve the existing migration, blank MOTD, timeout and missing-status expectations. Exercise historical YAML comments/keys, port and JVM precedence, invalid values, default and separate TCP/UDP port, failed and later successful startup, stale manager tasks, probe/stop overlap, early commands and truthful skip logs. | A confirmed default or override targets the wrong listener, transient startup stays stuck, stop/restart leaves or mutates an old generation, or legacy config loses operator data. |
| **CP5** after PATCH-08/09/10 | Barrier-driven unit and integration fixtures, real temporary SQLite and authorized account staging when available. | Exercise remove/re-add with late login, bounded child retry, current friend intent with old result, failure and rate-limit states, fresh activity ahead of expiry, partial account removal and restart. Compare history statements and duration for a fixed multi-account roster. Verify child disposal does not close root history and root shutdown closes it exactly once. | An old task changes replacement state, pending retry traffic spins, a fresh player is removed by stale expiry, or existing SQLite data is lost. |
| **CP6** after PATCH-11/12 | Artifact, dependency and release/installer checks on Windows and available supported Linux. | Keep two shaded outputs and packaged auth/shutdown tests. Compare resolved/shipped/host dependency ownership and relevant advisories. Verify hard-fork download/update/container paths, build without local-only inputs, wrapper checksum, installer rollback and release collision/resume dry runs. Compare Configurate graph and enum wire values across cleanup. | Install can silently fetch the original project, a failed transfer replaces a valid JAR, publishing reports false success, or a supported dependency/native target stops running. |
| **CP7** TEST-02 after integration | Fresh full build plus administrator and end-user platform tests. | Use the final checklist below. Reuse CP1, CP3 and CP5 inputs for request counts, recovery time and history statements. Record each live baseline, access prerequisite or gap. | Automated integration fails, a supported artifact cannot start, or a release decision relies on an unverified required live check. |

**Performance baselines.** Source permits one image download per returned entry before upload selection during startup/showcase refresh. Ordinary targeted repair already skips this path. Count downloads, mutations and elapsed time for unchanged input and startup/refresh. Compare distinct-XUID history queries per expiry sweep against the same roster, HTTP calls per friend event and recovery attempt counts/publication calls for an identical controlled loss. Production traffic timings were outside this review.

### Final coordinated regression checklist

- **Automated** Build both Shadow JARs and run all tracked tests in a fresh checkout. Verify lifecycle, directory ownership, auth/notification, friend queue, SQLite migration and artifact assertions. Reuse the built JARs across the platform checks.
- **Standalone administrator** Exercise a fresh config and copied legacy config/cache/history on Windows and available Linux. Check typed sign-in, invalid and explicit endpoints, startup after a transient failure, CLI before readiness, restart/stop and child login/remove.
- **Geyser administrator** Test a supported Geyser host with a default and separate signaling TCP port, wildcard bind and explicit override. Verify packaged class loading, login, passthrough, idle stop and stop with an in-progress normal join.
- **Bedrock player** On an authorized deployment, verify listing, MOTD and counts, discovery and join through both bootstraps. Confirm rejoin after the operator-controlled connection interruption, RTA renewal or accelerated fixture equivalent, and old-session grace and child rollover behavior. Exercise invite and expiry using test users.
- **Release** Dry-run the fork's installer and publish logic, verify artifact owners/names, media preservation and webhook limits, and report any platform or remote check left unverified. No actual publish is necessary to validate these fixtures.

## 9. Finding-to-Patch Coverage Matrix

The matrix lists every open finding once. P1-03, P1-05 and P1-06 were addressed on master and remain regression baselines. The §4 cleanup table identifies related removals and scope checks. P2-04 owns Xbox response and dump redaction. Relay and webhook cleanup are owned by PATCH-05 and PATCH-04 respectively.

| Finding ID | Priority | Implementation Patch | Run Order | Validation Checkpoint |
|---|---|---|---:|---|
| P0-01 | P0 | PATCH-01 | 1 | CP1 |
| P0-02 | P0 | PATCH-02 | 2 | CP1 |
| P1-01 | P1 | PATCH-01 | 1 | CP1 |
| P1-02 | P1 | PATCH-04 | 3 | CP2 |
| P1-04 | P1 | PATCH-07 | 6 | CP4 |
| P1-07 | P1 | PATCH-06 | 5 | CP3 |
| P1-08 | P1 | PATCH-08 | 7 | CP5 |
| P1-09 | P1 | PATCH-09 | 8 | CP5 |
| P1-10 | P1 | PATCH-10 | 9 | CP5 |
| P1-11 | P1 | PATCH-04 | 3 | CP2 |
| P1-12 | P1 | PATCH-11 | 10 | CP6 |
| P1-13 | P1 | PATCH-05 | 4 | CP3 |
| P1-14 | P1 | PATCH-06 | 5 | CP3 |
| P1-15 | P1 | PATCH-11 | 10 | CP6 |
| P2-01 | P2 | PATCH-02 | 2 | CP1 |
| P2-02 | P2 | PATCH-10 | 9 | CP5 |
| P2-03 | P2 | PATCH-11 | 10 | CP6 |
| P2-04 | P2 | PATCH-06 | 5 | CP3 |
| P2-05 | P2 | PATCH-07 | 6 | CP4 |
| P2-06 | P2 | PATCH-05 | 4 | CP3 |
| P3-01 | P3 | PATCH-12 | 11 | CP6 |

**Totals** 21 open findings (P0 2, P1 12, P2 6, P3 1), three prior findings addressed, 11 implementation patches, zero new testing infrastructure patches and one dedicated validation patch.
