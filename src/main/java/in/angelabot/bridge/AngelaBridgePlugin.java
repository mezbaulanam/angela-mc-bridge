package in.angelabot.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.papermc.paper.advancement.AdvancementDisplay;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.RandomAccessFile;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Monolithic single-file AngelaMCBridge plugin for Paper / Purpur / Spigot 1.20.4+.
 * Combines lifecycle, HTTPS bridge, heartbeat & command outbox, live console log tailing,
 * Minecraft event listeners (with live skin avatar URLs & friendly advancement titles),
 * and the /angela command executor in one class.
 */
public final class AngelaBridgePlugin extends JavaPlugin implements Listener, CommandExecutor {
    private final Gson gson = new Gson();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .build();

    private BukkitTask heartbeatTask;
    private BukkitTask logTailTask;
    private BukkitTask updateCheckTask;
    private long lastLogOffset = -1L;
    private String apiUrl;
    private String serverKey;
    private String edition;
    private final Map<String, String> linkedDiscordCache = new ConcurrentHashMap<>();
    private volatile boolean lastHeartbeatOk = false;
    private volatile String latestAvailableVersion = null;
    private volatile String latestDownloadUrl = null;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        reloadBridgeConfig();

        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("angela")).setExecutor(this);

        startHeartbeatLoop();
        startLogTailLoop();
        startUpdateCheckLoop();
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            try {
                new AngelaPlaceholderExpansion(this).register();
                getLogger().info("PlaceholderAPI expansion registered (%angela_*%).");
            } catch (Throwable ex) {
                getLogger().warning("Could not register PlaceholderAPI expansion: " + ex.getMessage());
            }
        }
        getLogger().info("AngelaMCBridge enabled.");
    }

    @Override
    public void onDisable() {
        if (heartbeatTask != null) {
            heartbeatTask.cancel();
            heartbeatTask = null;
        }
        if (logTailTask != null) {
            logTailTask.cancel();
            logTailTask = null;
        }
        if (updateCheckTask != null) {
            updateCheckTask.cancel();
            updateCheckTask = null;
        }
        getLogger().info("AngelaMCBridge disabled.");
    }

    public void reloadBridgeConfig() {
        reloadConfig();
        String url = getConfig().getString("api-url", "https://api.angelabot.in");
        this.apiUrl = (url == null ? "https://api.angelabot.in" : url.trim()).replaceAll("/+$", "");
        String key = getConfig().getString("server-key", "");
        this.serverKey = key == null ? "" : key.trim();
        this.edition = getConfig().getString("edition", "java");
        if (heartbeatTask != null) {
            heartbeatTask.cancel();
            startHeartbeatLoop();
        }
    }

    public void applySetup(String newApiUrl, String newServerKey) {
        String cleanUrl = newApiUrl.trim().replaceAll("/+$", "");
        String cleanKey = newServerKey.trim();
        getConfig().set("api-url", cleanUrl);
        getConfig().set("server-key", cleanKey);
        saveConfig();
        reloadBridgeConfig();
        Bukkit.getScheduler().runTaskAsynchronously(this, this::sendHeartbeat);
    }

    public boolean isConfigured() {
        return serverKey != null && serverKey.startsWith("angela_mc_");
    }

    public boolean isLastHeartbeatOk() {
        return lastHeartbeatOk;
    }

    public String getEdition() {
        return edition == null || edition.isBlank() ? "java" : edition.trim().toLowerCase();
    }

    public boolean isEventEnabled(String path) {
        return getConfig().getBoolean("events." + path, true);
    }

    // ---------------- Heartbeat & Live Log Tailing ----------------

    private void startHeartbeatLoop() {
        int seconds = Math.max(5, getConfig().getInt("heartbeat-seconds", 15));
        long ticks = seconds * 20L;
        heartbeatTask = Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::sendHeartbeat, 40L, ticks);
    }

    private void startLogTailLoop() {
        logTailTask = Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::shipNewLogLines, 80L, 60L);
    }

    private void startUpdateCheckLoop() {
        // Check 5 seconds after boot and every 6 hours thereafter (432,000 ticks).
        updateCheckTask = Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::checkForUpdates, 100L, 432000L);
    }

    private void checkForUpdates() {
        if (!isConfigured()) {
            return;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl + "/api/v1/minecraft/bridge/version"))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", "AngelaMCBridge/" + getDescription().getVersion())
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                return;
            }
            JsonObject json = gson.fromJson(resp.body(), JsonObject.class);
            if (json == null || !json.has("version")) {
                return;
            }
            String current = getDescription().getVersion().trim();
            String latest = json.get("version").getAsString().trim();
            if (!latest.isEmpty() && !latest.equalsIgnoreCase(current)) {
                latestAvailableVersion = latest;
                latestDownloadUrl = json.has("download_url") ? json.get("download_url").getAsString() : (apiUrl + "/api/v1/minecraft/bridge/jar/latest");
                String notes = json.has("notes") ? json.get("notes").getAsString() : "";
                getLogger().warning("\n"
                        + "╔══════════════════════════════════════════════════════════════════╗\n"
                        + "║     _   _ ____  ____    _  _____ _____    _    __     ___ _      ║\n"
                        + "║    | | | |  _ \\|  _ \\  / \\|_   _| ____|  / \\   \\ \\   / / | |     ║\n"
                        + "║    | | | | |_) | | | |/ _ \\ | | |  _|   / _ \\   \\ \\ / /| | |     ║\n"
                        + "║    | |_| |  __/| |_| / ___ \\| | | |___ / ___ \\   \\ V / | |_|     ║\n"
                        + "║     \\___/|_|   |____/_/   \\_\\_| |_____/_/   \\_\\   \\_/  |_(_)     ║\n"
                        + "╠══════════════════════════════════════════════════════════════════╣\n"
                        + "║  AngelaMCBridge update available!                                ║\n"
                        + "║  Current : " + padRight(current, 54) + "║\n"
                        + "║  Latest  : " + padRight(latest, 54) + "║\n"
                        + "║  Download: " + padRight(latestDownloadUrl, 54) + "║\n"
                        + (notes.isEmpty() ? "" : "║  Notes   : " + padRight(notes, 54) + "║\n")
                        + "╚══════════════════════════════════════════════════════════════════╝");
            } else {
                latestAvailableVersion = null;
            }
        } catch (Throwable ignored) {
            // Silently ignore transient network hiccups during update checks.
        }
    }

    private static String padRight(String value, int width) {
        String s = value == null ? "" : value.replace("\n", " ");
        if (s.length() > width) {
            return s.substring(0, Math.max(0, width - 1)) + "…";
        }
        return s + " ".repeat(width - s.length());
    }

    private void shipNewLogLines() {
        if (!isConfigured() || !getConfig().getBoolean("stream-console-logs", true)) {
            return;
        }
        Path logPath = Path.of("logs", "latest.log");
        if (!Files.exists(logPath)) {
            return;
        }
        try (RandomAccessFile raf = new RandomAccessFile(logPath.toFile(), "r")) {
            long len = raf.length();
            if (lastLogOffset < 0 || len < lastLogOffset) {
                lastLogOffset = Math.max(0L, len - 4096L);
            }
            if (len <= lastLogOffset) {
                return;
            }
            raf.seek(lastLogOffset);
            List<String> lines = new ArrayList<>();
            String raw;
            while ((raw = raf.readLine()) != null && lines.size() < 40) {
                String utf = new String(raw.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8).trim();
                if (!utf.isEmpty()) {
                    lines.add(utf);
                }
            }
            lastLogOffset = raf.getFilePointer();
            if (lines.isEmpty()) {
                return;
            }
            JsonObject payload = new JsonObject();
            JsonArray arr = new JsonArray();
            lines.forEach(arr::add);
            payload.add("lines", arr);
            postJson("/api/v1/minecraft/bridge/logs", payload);
        } catch (Throwable ignored) {
            // Silent retry on next tick.
        }
    }

    public void sendHeartbeat() {
        if (!isConfigured()) {
            return;
        }
        JsonObject payload = new JsonObject();
        JsonArray players = new JsonArray();
        for (Player p : Bukkit.getOnlinePlayers()) {
            JsonObject po = new JsonObject();
            po.addProperty("name", p.getName());
            po.addProperty("uuid", p.getUniqueId().toString());
            po.addProperty("world", p.getWorld().getName());
            players.add(po);
        }
        payload.addProperty("online_players", players.size());
        payload.addProperty("max_players", Bukkit.getMaxPlayers());
        payload.addProperty("version", Bukkit.getMinecraftVersion());
        payload.addProperty("plugin_version", getDescription().getVersion());
        try {
            double[] tps = Bukkit.getTPS();
            if (tps.length > 0) {
                payload.addProperty("tps", Math.min(20.0, Math.round(tps[0] * 100.0) / 100.0));
            }
        } catch (Throwable ignored) {
            // Spigot forks without getTPS omit TPS cleanly.
        }
        payload.add("players", players);

        try {
            JsonObject res = postJson("/api/v1/minecraft/bridge/heartbeat", payload);
            lastHeartbeatOk = res != null && res.has("ok") && res.get("ok").getAsBoolean();
            if (res != null && res.has("commands") && res.get("commands").isJsonArray()) {
                handlePendingCommands(res.getAsJsonArray("commands"));
            }
        } catch (Exception ex) {
            lastHeartbeatOk = false;
            getLogger().warning("Heartbeat failed: " + ex.getMessage());
        }
    }

    public void sendEventAsync(String eventType, JsonObject payload) {
        if (!isConfigured()) {
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("event_type", eventType);
        body.add("payload", payload);

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                JsonObject res = postJson("/api/v1/minecraft/bridge/events", body);
                if (res != null && res.has("commands") && res.get("commands").isJsonArray()) {
                    handlePendingCommands(res.getAsJsonArray("commands"));
                }
            } catch (Exception ex) {
                getLogger().warning("Event send failed (" + eventType + "): " + ex.getMessage());
            }
        });
    }

    public JsonObject verifyLink(String uuid, String username, String code) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("uuid", uuid);
        body.addProperty("username", username);
        body.addProperty("edition", getEdition());
        if (code != null && !code.isBlank()) {
            body.addProperty("code", code.trim().toUpperCase());
        }
        return postJson("/api/v1/minecraft/bridge/link/verify", body);
    }

    private void handlePendingCommands(JsonArray commands) {
        if (commands == null || commands.isEmpty()) {
            return;
        }
        if (!getConfig().getBoolean("allow-remote-commands", true)) {
            return;
        }
        Bukkit.getScheduler().runTask(this, () -> {
            List<JsonObject> results = new ArrayList<>();
            for (JsonElement el : commands) {
                if (!el.isJsonObject()) continue;
                JsonObject cmdObj = el.getAsJsonObject();
                String cmdId = cmdObj.has("cmd_id") ? cmdObj.get("cmd_id").getAsString() : "";
                String command = cmdObj.has("command") ? cmdObj.get("command").getAsString() : "";
                if (cmdId.isBlank() || command.isBlank()) continue;

                boolean ok;
                String output;
                try {
                    ok = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
                    output = ok ? "Executed" : "Command returned false";
                } catch (Exception ex) {
                    ok = false;
                    output = ex.getMessage() == null ? "Execution error" : ex.getMessage();
                }

                JsonObject resObj = new JsonObject();
                resObj.addProperty("cmd_id", cmdId);
                resObj.addProperty("ok", ok);
                resObj.addProperty("result", output);
                results.add(resObj);
            }

            if (!results.isEmpty()) {
                Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                    JsonObject ack = new JsonObject();
                    JsonArray arr = new JsonArray();
                    results.forEach(arr::add);
                    ack.add("results", arr);
                    try {
                        postJson("/api/v1/minecraft/bridge/commands/ack", ack);
                    } catch (Exception ex) {
                        getLogger().warning("Command ack failed: " + ex.getMessage());
                    }
                });
            }
        });
    }

    private JsonObject postJson(String path, JsonObject body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl + path))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .header("X-Angela-MC-Key", serverKey)
                .header("User-Agent", "AngelaMCBridge/1.0")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(body)))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.body() == null || resp.body().isBlank()) {
            return new JsonObject();
        }
        return gson.fromJson(resp.body(), JsonObject.class);
    }

    // ---------------- Event Listeners ----------------

    private String resolveAvatarUrl(Player p) {
        try {
            URL skinUrl = p.getPlayerProfile().getTextures().getSkin();
            if (skinUrl != null) {
                String path = skinUrl.getPath();
                int slash = path.lastIndexOf('/');
                if (slash >= 0 && slash + 1 < path.length()) {
                    String hash = path.substring(slash + 1);
                    if (hash.length() >= 16) {
                        return "https://mc-heads.net/avatar/" + hash;
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall back cleanly to username lookup for cracked/offline servers.
        }
        return "https://mc-heads.net/avatar/" + p.getName();
    }

    private JsonObject basePlayerPayload(Player p) {
        JsonObject o = new JsonObject();
        o.addProperty("player", p.getName());
        o.addProperty("uuid", p.getUniqueId().toString());
        o.addProperty("world", p.getWorld().getName());
        o.addProperty("avatar_url", resolveAvatarUrl(p));
        return o;
    }

    public String getCachedDiscordId(String uuid) {
        return uuid == null ? "" : linkedDiscordCache.getOrDefault(uuid.toLowerCase(), "");
    }

    private void refreshPlayerLinkAsync(String uuid) {
        if (!isConfigured() || uuid == null || uuid.isBlank()) {
            return;
        }
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(apiUrl + "/api/v1/minecraft/bridge/players/" + uuid))
                        .timeout(Duration.ofSeconds(6))
                        .header("X-Angela-MC-Key", serverKey)
                        .header("User-Agent", "AngelaMCBridge/" + getDescription().getVersion())
                        .GET()
                        .build();
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200 || resp.body() == null) return;
                JsonObject json = gson.fromJson(resp.body(), JsonObject.class);
                if (json != null && json.has("linked") && json.get("linked").getAsBoolean() && json.has("link") && json.get("link").isJsonObject()) {
                    JsonObject link = json.getAsJsonObject("link");
                    if (link.has("discord_id")) {
                        linkedDiscordCache.put(uuid.toLowerCase(), link.get("discord_id").getAsString());
                        return;
                    }
                }
                linkedDiscordCache.remove(uuid.toLowerCase());
            } catch (Throwable ignored) {
                // Keep prior cache value on transient failures.
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        refreshPlayerLinkAsync(event.getPlayer().getUniqueId().toString());
        if (!isEventEnabled("player-join")) return;
        sendEventAsync("player_join", basePlayerPayload(event.getPlayer()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        linkedDiscordCache.remove(event.getPlayer().getUniqueId().toString().toLowerCase());
        if (!isEventEnabled("player-quit")) return;
        sendEventAsync("player_quit", basePlayerPayload(event.getPlayer()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        if (!isEventEnabled("player-death")) return;
        Player victim = event.getEntity();
        JsonObject o = basePlayerPayload(victim);
        String msg = event.deathMessage() != null
                ? PlainTextComponentSerializer.plainText().serialize(event.deathMessage())
                : victim.getName() + " died";
        o.addProperty("death_message", msg);
        if (victim.getKiller() != null) {
            o.addProperty("killer", victim.getKiller().getName());
        }
        sendEventAsync("player_death", o);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    @SuppressWarnings("deprecation")
    public void onChat(AsyncPlayerChatEvent event) {
        if (!isEventEnabled("player-chat")) return;
        JsonObject o = basePlayerPayload(event.getPlayer());
        o.addProperty("message", event.getMessage());
        sendEventAsync("player_chat", o);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAdvancement(PlayerAdvancementDoneEvent event) {
        if (!isEventEnabled("advancement")) return;
        String key = event.getAdvancement().getKey().getKey();
        if (key.startsWith("recipes/")) return;
        JsonObject o = basePlayerPayload(event.getPlayer());
        o.addProperty("advancement_key", key);
        String displayTitle = key;
        try {
            AdvancementDisplay disp = event.getAdvancement().getDisplay();
            if (disp != null && disp.title() != null) {
                String plain = PlainTextComponentSerializer.plainText().serialize(disp.title()).trim();
                if (!plain.isEmpty()) {
                    displayTitle = plain;
                }
            }
        } catch (Throwable ignored) {
            // Keep key fallback if display metadata unavailable.
        }
        o.addProperty("advancement", displayTitle);
        sendEventAsync("advancement", o);
    }

    // ---------------- /angela Command Executor ----------------

    @Override
    @SuppressWarnings("deprecation")
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage(ChatColor.AQUA + "[Angela] " + ChatColor.WHITE + "Usage: /angela <link [code] | setup <api-url> <server-key> | status | reload>");
            return true;
        }

        String sub = args[0].toLowerCase();
        if (sub.equals("setup")) {
            if (!sender.hasPermission("angela.admin")) {
                sender.sendMessage(ChatColor.RED + "You don't have permission for this command.");
                return true;
            }
            if (args.length < 3) {
                sender.sendMessage(ChatColor.YELLOW + "[Angela] Usage: /angela setup <api-url> <server-key>");
                return true;
            }
            String newUrl = args[1].trim();
            String newKey = args[2].trim();
            if (!newUrl.startsWith("http://") && !newUrl.startsWith("https://")) {
                sender.sendMessage(ChatColor.RED + "[Angela] API URL must start with http:// or https://");
                return true;
            }
            if (!newKey.startsWith("angela_mc_")) {
                sender.sendMessage(ChatColor.RED + "[Angela] Server key must start with angela_mc_");
                return true;
            }
            applySetup(newUrl, newKey);
            sender.sendMessage(ChatColor.GREEN + "[Angela] Saved config.yml and started connecting! Check /angela status in a few seconds.");
            return true;
        }

        if (sub.equals("status")) {
            if (!sender.hasPermission("angela.admin")) {
                sender.sendMessage(ChatColor.RED + "You don't have permission for this command.");
                return true;
            }
            if (!isConfigured()) {
                sender.sendMessage(ChatColor.YELLOW + "[Angela] Server key is not set in config.yml yet.");
            } else {
                sender.sendMessage(ChatColor.AQUA + "[Angela] Bridge: " + (isLastHeartbeatOk()
                        ? ChatColor.GREEN + "Connected"
                        : ChatColor.RED + "Waiting for heartbeat"));
                if (latestAvailableVersion != null) {
                    sender.sendMessage(ChatColor.YELLOW + "[Angela] Update available: v" + latestAvailableVersion
                            + " (current v" + getDescription().getVersion() + ") — " + latestDownloadUrl);
                }
            }
            return true;
        }

        if (sub.equals("reload")) {
            if (!sender.hasPermission("angela.admin")) {
                sender.sendMessage(ChatColor.RED + "You don't have permission for this command.");
                return true;
            }
            reloadBridgeConfig();
            sender.sendMessage(ChatColor.GREEN + "[Angela] Configuration reloaded.");
            return true;
        }

        if (sub.equals("link")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Only players can run /angela link.");
                return true;
            }
            if (!isConfigured()) {
                player.sendMessage(ChatColor.RED + "[Angela] This server hasn't connected Angela yet.");
                return true;
            }
            String code = args.length >= 2 ? args[1].trim().toUpperCase() : "";
            String uuid = player.getUniqueId().toString();
            String name = player.getName();

            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                try {
                    JsonObject res = verifyLink(uuid, name, code);
                    boolean ok = res.has("ok") && res.get("ok").getAsBoolean();
                    boolean linked = res.has("linked") && res.get("linked").getAsBoolean();
                    if (ok && linked) {
                        if (res.has("link") && res.get("link").isJsonObject()) {
                            JsonObject linkObj = res.getAsJsonObject("link");
                            if (linkObj.has("discord_id")) {
                                linkedDiscordCache.put(uuid.toLowerCase(), linkObj.get("discord_id").getAsString());
                            }
                        }
                        player.sendMessage(ChatColor.GREEN + "[Angela] Your Minecraft account is now linked to Discord!");
                    } else if (ok && res.has("code")) {
                        String newCode = res.get("code").getAsString();
                        player.sendMessage(ChatColor.AQUA + "[Angela] Run " + ChatColor.YELLOW + "/mc link " + newCode
                                + ChatColor.AQUA + " in Discord to finish linking.");
                    } else {
                        String err = res.has("error") ? res.get("error").getAsString() : "Link failed.";
                        player.sendMessage(ChatColor.RED + "[Angela] " + err);
                    }
                } catch (Exception ex) {
                    player.sendMessage(ChatColor.RED + "[Angela] Could not reach Angela API: " + ex.getMessage());
                }
            });
            return true;
        }

        sender.sendMessage(ChatColor.AQUA + "[Angela] " + ChatColor.WHITE + "Usage: /angela <link [code] | setup <api-url> <server-key> | status | reload>");
        return true;
    }

    /** Optional PlaceholderAPI expansion (%angela_linked%, %angela_discord_id%, %angela_edition%, %angela_connected%). */
    private static final class AngelaPlaceholderExpansion extends me.clip.placeholderapi.expansion.PlaceholderExpansion {
        private final AngelaBridgePlugin plugin;

        AngelaPlaceholderExpansion(AngelaBridgePlugin plugin) {
            this.plugin = plugin;
        }

        @Override
        public String getIdentifier() {
            return "angela";
        }

        @Override
        public String getAuthor() {
            return "Angela Bot";
        }

        @Override
        public String getVersion() {
            return plugin.getDescription().getVersion();
        }

        @Override
        public boolean persist() {
            return true;
        }

        @Override
        public String onRequest(org.bukkit.OfflinePlayer player, String params) {
            String key = params == null ? "" : params.toLowerCase();
            if (key.equals("connected")) {
                return String.valueOf(plugin.isLastHeartbeatOk());
            }
            if (key.equals("edition")) {
                return plugin.getEdition();
            }
            if (player == null) {
                return "";
            }
            String discordId = plugin.getCachedDiscordId(player.getUniqueId().toString());
            if (key.equals("linked")) {
                return discordId.isEmpty() ? "false" : "true";
            }
            if (key.equals("discord_id")) {
                return discordId;
            }
            return null;
        }
    }
}
