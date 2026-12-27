# AngelaMCBridge (Paper / Purpur 1.20.4+)

Lightweight, zero-RCON companion plugin that connects one or more Minecraft servers to **Angela Bot** (`https://angelabot.in`).

## Features
- **No open ports required:** Polls Angela over outbound HTTPS every 15s (works behind NAT, Pterodactyl, and shared hosts).
- **Multi-server ready:** Connect multiple Minecraft servers to one Discord server, each with its own SHA-256 hashed key.
- **Two-way account linking:** `/angela link [code]` in-game and `/mc link [code]` in Discord (Java UUID & Bedrock XUID).
- **Events & TagScripts:** Forwards join, quit, death (with `{killer}`), chat, and advancement events (friendly display title + `{advancement_key}` + live skin `{avatar_url}`).
- **Queued console commands:** Run console commands from Discord `/mc run`, Event Rules, or Store/Economy purchases (can be toggled off with `allow-remote-commands: false`).
- **Live console log streaming:** Optionally tails `logs/latest.log` to your dashboard's Console tab (`stream-console-logs: true/false`).
- **No silent auto-updater:** Checks `/api/v1/minecraft/bridge/version` and prints a console notice if a newer release is available.
- **PlaceholderAPI expansion (optional):** `%angela_linked%`, `%angela_discord_id%`, `%angela_edition%`, and `%angela_connected%` (cached asynchronously — zero main-thread lag).
- **Pterodactyl / Pelican Egg:** Import `pterodactyl-egg-angela-paper.json` for 1-click Paper + AngelaMCBridge server deployments.

## Compatibility
- **Server software:** Paper, Purpur, or Paper-based forks (`1.20.4+`)
- **Java:** Java 21+
- **External dependencies:** None

## Install
1. Download `AngelaMCBridge-1.0.0.jar` from Releases (or get a pre-configured single JAR directly from your Angela Dashboard under **Minecraft → Servers → Setup**).
2. Drop the `.jar` into your server's `plugins/` folder and restart.
3. Run one command in your server console:
   ```text
   /angela setup https://api.angelabot.in <YOUR_ANGELA_MC_KEY>
   ```
4. Verify with `/angela status` (in-game/console) and `/mc status` (in Discord).

## Commands & Permissions
| Command | Permission | Description |
| :--- | :--- | :--- |
| `/angela link [code]` | `angela.link` (default: everyone) | Link your Minecraft account to Discord |
| `/angela setup <url> <key>` | `angela.admin` (default: OP) | Save API URL & key and connect immediately |
| `/angela status` | `angela.admin` (default: OP) | Check bridge connection & update status |
| `/angela reload` | `angela.admin` (default: OP) | Reload `config.yml` |

## Configuration (`plugins/AngelaMCBridge/config.yml`)
```yaml
api-url: "https://api.angelabot.in"
server-key: "PASTE_ANGELA_MC_KEY_HERE"
heartbeat-seconds: 15
edition: "java"
allow-remote-commands: true
stream-console-logs: true
events:
  player-join: true
  player-quit: true
  player-death: true
  player-chat: true
  advancement: true
```

## Privacy & Data Sent
This plugin only communicates with the `api-url` configured in `config.yml` (default: `https://api.angelabot.in`) over HTTPS using your server-specific `X-Angela-MC-Key`:
- Server heartbeat: online player names/UUIDs/worlds, player count, max players, Minecraft version, plugin version, and TPS.
- Enabled events: join, quit, death message/killer, chat text, advancement title/key, and skin avatar URL.
- Console logs (when `stream-console-logs: true`): new lines appended to `logs/latest.log`.

## Build from Source
Requires Java 21 and Maven:
```bash
mvn clean package
```
Output JAR: `target/AngelaMCBridge-1.0.0.jar`.

## License
[MIT](LICENSE)
