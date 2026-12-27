package in.angelabot.bridge.velocity;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight Velocity 3.3+ proxy bridge for Angela Bot.
 * Reports global proxy player count, join/leave events, and executes queued proxy commands over HTTPS.
 */
@Plugin(
        id = "angelamcbridge",
        name = "AngelaMCBridge-Velocity",
        version = "1.1.0",
        description = "Multi-server Velocity proxy bridge for Angela Bot.",
        authors = {"Angela Bot"}
)
public final class AngelaVelocityPlugin {
    private final ProxyServer server;
    private final Logger logger;
    private final Path dataDir;
    private final Gson gson = new Gson();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .build();

    private String apiUrl = "https://api.angelabot.in";
    private String serverKey = "";

    @Inject
    public AngelaVelocityPlugin(ProxyServer server, Logger logger, @DataDirectory Path dataDir) {
        this.server = server;
        this.logger = logger;
        this.dataDir = dataDir;
    }

    @Subscribe
    public void onProxyInit(ProxyInitializeEvent event) {
        loadConfig();
        server.getScheduler()
                .buildTask(this, this::sendHeartbeat)
                .delay(2, TimeUnit.SECONDS)
                .repeat(15, TimeUnit.SECONDS)
                .schedule();
        logger.info("AngelaMCBridge-Velocity enabled.");
    }

    private void loadConfig() {
        try {
            Files.createDirectories(dataDir);
            Path cfg = dataDir.resolve("bridge.properties");
            if (!Files.exists(cfg)) {
                Files.writeString(
                        cfg,
                        "api-url=https://api.angelabot.in\nserver-key=PASTE_ANGELA_MC_KEY_HERE\n",
                        StandardCharsets.UTF_8
                );
            }
            Properties props = new Properties();
            try (var in = Files.newBufferedReader(cfg, StandardCharsets.UTF_8)) {
                props.load(in);
            }
            apiUrl = props.getProperty("api-url", "https://api.angelabot.in").trim().replaceAll("/+$", "");
            serverKey = props.getProperty("server-key", "").trim();
        } catch (Exception ex) {
            logger.warn("Could not read bridge.properties: {}", ex.getMessage());
        }
    }

    private boolean isConfigured() {
        return serverKey != null && serverKey.startsWith("angela_mc_");
    }

    private void sendHeartbeat() {
        if (!isConfigured()) return;
        JsonObject payload = new JsonObject();
        JsonArray players = new JsonArray();
        for (Player p : server.getAllPlayers()) {
            JsonObject po = new JsonObject();
            po.addProperty("name", p.getUsername());
            po.addProperty("uuid", p.getUniqueId().toString());
            po.addProperty("world", p.getCurrentServer().map(s -> s.getServerInfo().getName()).orElse("proxy"));
            players.add(po);
        }
        payload.addProperty("online_players", players.size());
        payload.addProperty("max_players", server.getConfiguration().getShowMaxPlayers());
        payload.addProperty("version", server.getVersion().getVersion());
        payload.addProperty("plugin_version", "1.1.0-velocity");
        payload.add("players", players);
        try {
            JsonObject res = postJson("/api/v1/minecraft/bridge/heartbeat", payload);
            if (res != null && res.has("commands") && res.get("commands").isJsonArray()) {
                for (JsonElement el : res.getAsJsonArray("commands")) {
                    if (!el.isJsonObject()) continue;
                    JsonObject cmd = el.getAsJsonObject();
                    String cmdStr = cmd.has("command") ? cmd.get("command").getAsString() : "";
                    String cmdId = cmd.has("cmd_id") ? cmd.get("cmd_id").getAsString() : "";
                    if (!cmdStr.isBlank() && !cmdId.isBlank()) {
                        server.getCommandManager().executeAsync(server.getConsoleCommandSource(), cmdStr)
                                .thenAccept(ok -> ackCommand(cmdId, ok, ok ? "Executed" : "Failed"));
                    }
                }
            }
        } catch (Exception ex) {
            logger.warn("Proxy heartbeat failed: {}", ex.getMessage());
        }
    }

    private void ackCommand(String cmdId, boolean ok, String output) {
        JsonObject res = new JsonObject();
        res.addProperty("cmd_id", cmdId);
        res.addProperty("ok", ok);
        res.addProperty("result", output);
        JsonArray arr = new JsonArray();
        arr.add(res);
        JsonObject body = new JsonObject();
        body.add("results", arr);
        try {
            postJson("/api/v1/minecraft/bridge/commands/ack", body);
        } catch (Exception ignored) {
        }
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent event) {
        if (!isConfigured()) return;
        JsonObject p = new JsonObject();
        p.addProperty("player", event.getPlayer().getUsername());
        p.addProperty("uuid", event.getPlayer().getUniqueId().toString());
        p.addProperty("world", "proxy");
        p.addProperty("avatar_url", "https://mc-heads.net/avatar/" + event.getPlayer().getUsername());
        sendEvent("player_join", p);
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        if (!isConfigured()) return;
        JsonObject p = new JsonObject();
        p.addProperty("player", event.getPlayer().getUsername());
        p.addProperty("uuid", event.getPlayer().getUniqueId().toString());
        p.addProperty("world", "proxy");
        p.addProperty("avatar_url", "https://mc-heads.net/avatar/" + event.getPlayer().getUsername());
        sendEvent("player_quit", p);
    }

    private void sendEvent(String eventType, JsonObject payload) {
        JsonObject body = new JsonObject();
        body.addProperty("event_type", eventType);
        body.add("payload", payload);
        server.getScheduler().buildTask(this, () -> {
            try {
                postJson("/api/v1/minecraft/bridge/events", body);
            } catch (Exception ex) {
                logger.warn("Proxy event {} failed: {}", eventType, ex.getMessage());
            }
        }).schedule();
    }

    private JsonObject postJson(String path, JsonObject body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl + path))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .header("X-Angela-MC-Key", serverKey)
                .header("User-Agent", "AngelaMCBridge-Velocity/1.0")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(body)))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.body() == null || resp.body().isBlank()) return new JsonObject();
        return gson.fromJson(resp.body(), JsonObject.class);
    }
}
