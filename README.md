# MCXboxBroadcast
[![License: GPL-3.0](https://img.shields.io/github/license/MCXboxBroadcast/Broadcaster)](LICENSE)
[![Build Release](https://github.com/Crosis47/MC-XBOXLiveBroadcaster/actions/workflows/release.yml/badge.svg)](https://github.com/Crosis47/MC-XBOXLiveBroadcaster/actions/workflows/release.yml)
[![Discord](https://img.shields.io/discord/1139621390908133396?label=discord&color=5865F2)](https://discord.gg/Tp3tA2kdCN)

A simple tool that broadcasts an existing [Geyser](https://github.com/GeyserMC/Geyser)/Bedrock server over Xbox Live.

This shows up to the authenticated accounts friends in-game as a joinable session.

![Example screenshot](https://github.com/user-attachments/assets/aa82e305-a7ec-4d6f-8537-3d02b272957c)

# DISCLAIMER
You use this project at your own risk, the contributors are not responsible for any damage or loss caused by the software. We suggest you use an alt account for running the tool in case the account is banned as we emulate some features of a client which may or may not be against TOS.

## Features
 - Syncing of MOTD and other server details
 - Automatic friend list management
 - Easy Geyser integration (as an extension)
 - Shows as online and playing Minecraft in the Xbox app and website
 - Multi-account support
 - Web manager for larger networks
 - Uploading of a custom image for the account (see below for more info)

## Pterodactyl Panel
There is an egg for easy instance creation supplied for [Pterodactyl Panel](https://pterodactyl.io/), this being `egg-m-c-xbox-broadcast.json`

The egg updates and installs from the [fork's GitHub releases](https://github.com/Crosis47/MC-XBOXLiveBroadcaster/releases). Both downloads require a published fork release. Until then, use the standalone JAR from a local build.

## Docker
The fork's master release workflow publishes its standalone image to `ghcr.io/crosis47/standalone` for Linux AMD64 and ARM64, with build-number, `master`, and `latest` tags. The fork image is pending public availability. Run this once the package is published and accessible.

```bash
docker run --rm -it -v /path/to/config:/opt/app/config ghcr.io/crosis47/standalone:latest
```

The upstream image is available separately as `ghcr.io/mcxboxbroadcast/standalone:latest`.

## Installation
### Extension
1. Download `MCXboxBroadcastExtension.jar` from the fork's releases or build it locally
2. Drop the extension into the Geyser `extensions` folder
3. Restart the server
4. Wait for the extension to start and present you with an authentication code
   - `To sign in, use a web browser to open the page https://www.microsoft.com/link and enter the code XXXXXXXX to authenticate.`
5. Follow the link and enter the code
6. Login to the account you want to use
7. Add the account as a friend on Xbox LIVE
8. Check the friends tab ingame and you should see the server listed

### Standalone
1. Download `MCXboxBroadcastStandalone.jar` from the fork's releases or build it locally
2. Start the jar file using `java -jar MCXboxBroadcastStandalone.jar`
3. Wait for the standalone process to start and present you with an authentication code
    - `To sign in, use a web browser to open the page https://www.microsoft.com/link and enter the code XXXXXXXX to authenticate.`
4. Follow the link and enter the code
5. Login to the account you want to use
6. Add the account as a friend on Xbox LIVE
7. Set `session.remote-address` and `session.remote-port` in `config.yml` to the target's NetherNet HTTP(S) signaling hostname and TCP port
8. Restart the tool
9. Check the friends tab ingame and you should see the server listed

## Building from source

Run `./gradlew build` with JDK 21 and a discoverable JDK 17 for the build-logic toolchain. Core and standalone production code compile with the Java 17 API target. The Geyser extension and test fixtures target Java 21. The two runnable artifacts are in `bootstrap/standalone/build/libs` and `bootstrap/geyser/build/libs`. Use `-PuseMavenLocal=true` when testing a locally published dependency.

OpenCollab snapshots are required for Cloudburst Bedrock codec and NetherNet transport, Geyser 2.12.1, and Geyser's Configurate fork. The direct dependencies use timestamped builds in `gradle/libs.versions.toml`. The upstream POMs also reference snapshots of Cloudburst protocol/transport common and math, Configurate core, Geyser common, and Geyser events. Update the Modrinth Java Edition target alongside the Geyser build and verify it against the [Geyser version catalog](https://github.com/GeyserMC/Geyser/blob/dad26db885a0a5ef53f244a4e1b635b5f275d7a2/gradle/libs.versions.toml) and [published Modrinth metadata](https://modrinth.com/plugin/mcxboxbroadcast/version/166).

Both JARs ship SQLite JNI for glibc Linux x86-64/ARM64, Windows x86-64/ARM64, macOS x86-64/ARM64, and FreeBSD x86-64. Standalone bundles JLine with JNA for these platforms and uses the stock Log4j console and file configuration. The native libraries need a writable, loadable temporary directory. The Geyser host supplies its API and logging implementation. The extension isolates the Cloudburst transport and protocol, Netty, and the Java Brotli/Zstandard auth decoders. Cloudburst math keeps its service names for lookup by the host thread.

Rerun a failed master release from the original Actions run while its tag is the highest numbered tag. The retry replaces draft assets and verifies the downloaded bytes against the build before publishing. Once GitHub publishes the release, a retry reuses its assets for downstream publication. Modrinth verifies any existing upload against the released JAR. Modrinth publication and Manager dispatch are upstream-only.

If a draft is stranded and you want to release a newer master commit, delete the abandoned draft in GitHub Releases and leave its numbered Git tag in place. Release the newer commit through the normal workflow. The reserved number stays consumed, and the new release notes include changes since the last published numbered release. The fork uses imported upstream tag `166` as the notes boundary for its first release. A higher reservation blocks retries of the old release build. Docker checks GitHub's current latest release before updating the `master` and `latest` image tags.

### NetherNet signaling endpoint

The configured address must serve `/v1/join` over HTTP or HTTPS. Broadcaster sends join offers to this endpoint over TCP. The Bedrock gameplay port carries WebRTC traffic over UDP and may have a different port number.

- With Geyser's built-in signaling, the extension's `auto` settings use the local bind address and Geyser's signaling TCP port. Geyser uses the Bedrock port by default. A standalone Broadcaster on the same host defaults to `127.0.0.1:19132`.
- With external signaling such as Warden, set `remote-address` to the hostname assigned to your server and `remote-port` to its HTTPS port, usually `443`. If you use a tunnel, use the address and port that forward the signaling endpoint over TCP.
- In standalone mode, `query-server: false` uses the configured session name and player counts. Player joins still use the signaling endpoint.

If the server is missing from the Minecraft friends list, check that Broadcaster started and reported successful Xbox session creation. If the server is listed but players cannot join, try a direct Bedrock connection first and check the target's signaling startup log. A successful Xbox session can still point to an unavailable endpoint.

### Standalone friend expiry

When friend expiry is enabled, Standalone records activity after forwarding a NetherNet answer for an offer with a validated Xbox identity. This measures signaling activity. The player's subsequent game login happens on the target server. The primary and sub-accounts share the same activity history, so one validated relay refreshes the timer for every account.

## Manager
There is a web manager available for donators. After joining the relevent [GitHub sponsors](https://github.com/sponsors/rtm516) tier you will be able to access its builds at https://github.com/MCXboxBroadcast/Manager/releases

Note: This also requires a MongoDB instance to be running

<details>
   <summary>Screenshots</summary>

   ![Bots view](https://github.com/user-attachments/assets/e4760c93-a146-45b9-b029-fd3c5c6e7bea)
   ![Bot info](https://github.com/user-attachments/assets/462f1d8b-c8ab-42e0-ab0e-cb335fc00ab4)
   ![Bot options](https://github.com/user-attachments/assets/f603d51f-f59e-4a49-b2a5-ffeb074109e8)
   ![Server options](https://github.com/user-attachments/assets/e203eac3-7190-4510-9f5b-ef87de507cab)
   ![Manager settings](https://github.com/user-attachments/assets/11f85c70-9b50-4039-bddb-961833b7d11e)
</details>

## Webhook notifications

Notifications are off by default. Slack incoming webhooks and Discord webhook URLs ending in `/slack` use the same templates. Keep the webhook URL private. The default sign-in template forwards a short-lived Microsoft device code that can link the running Broadcaster to an account. Use a private channel visible only to trusted operators, or omit the code placeholder (the second `%s`) to keep the code in the local console. Keep console logs with sign-in instructions private as well.

## Custom Image
![Custom image](https://github.com/user-attachments/assets/b00832fd-8fa6-4c7a-b764-342bcf6fc037)

Place `screenshot.jpg` next to `config.yml` to sync an optional featured image on the broadcasting account’s profile page. The broadcast starts even if the gallery is unavailable.

The best settings for this image are `1200x675`, quality `90` and chroma subsampling `4:2:0`.

Broadcaster reuses a matching featured image or requests that a new upload be featured. Existing gallery media is preserved. If the screenshot matches an unfeatured item, select that item on the profile page. Sync can also stop if the gallery response cannot confirm featuring or serves images from an unsupported host. Confirmed changes can take a few minutes to appear in-game.

Gallery downloads use HTTPS on `persona.franchise.minecraft-services.net`, `persona-secondary.franchise.minecraft-services.net`, or `cdn.gatherings.franchise.minecraft-services.net`. Only the two Persona hosts receive gallery credentials.

## Commands
For the extension version prefix with `/mcxboxbroadcast`

| Command | Description |
| --- | --- |
| `exit` (Standalone Only) | Exits the program |
| `restart` | Restarts the tool |
| `dumpsession` | Dumps the current session data to files for debugging |
| `accounts list` | Lists the accounts that are currently in use and their friend count |
| `accounts add <sub-session-id>` | Adds an account to the list of accounts to use |
| `accounts remove <sub-session-id>` | Removes an account from the list of accounts to use |

## Custom NetherNet relays

If your `SessionManagerCore` subclass overrode `setupNetherNet()`, move relay construction to
`newRelay(long, String, BiConsumer<HttpRelaySignaling, Throwable>)` and recompile it. Return a fresh,
unconnected relay and pass the supplied disconnect listener to its constructor. The session manager
connects the relay, waits for TURN readiness, and coordinates publication, repair, and shutdown.
Direct callers can still use the six-argument `HttpRelaySignaling` constructor.
