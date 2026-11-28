package com.bulletrani.socket;

import com.corundumstudio.socketio.AuthTokenResult;
import com.corundumstudio.socketio.HandshakeData;
import com.corundumstudio.socketio.SocketIOClient;
import com.corundumstudio.socketio.SocketIOServer;
import com.corundumstudio.socketio.namespace.Namespace;
import com.bulletrani.engine.CrashEngine;
import com.bulletrani.security.JwtService;
import com.bulletrani.store.DataStore;
import com.bulletrani.store.Models.User;
import io.jsonwebtoken.Claims;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class SocketEventHandlers {
  private final SocketIOServer server;
  private final SocketIOConfig socketIOConfig;
  private final CrashEngine engine;
  private final JwtService jwt;
  private final DataStore db;

  public SocketEventHandlers(SocketIOServer server, SocketIOConfig socketIOConfig, CrashEngine engine,
                             JwtService jwt, DataStore db) {
    this.server = server;
    this.socketIOConfig = socketIOConfig;
    this.engine = engine;
    this.jwt = jwt;
    this.db = db;
  }

  @PostConstruct
  public void register() {
    server.getNamespace(Namespace.DEFAULT_NAME).addAuthTokenListener((authData, client) -> {
      String token = cleanAuthObject(authData);
      if (token != null) {
        bindUserFromToken(client, token);
      }
      return AuthTokenResult.AuthTokenResultSuccess;
    });
    server.addConnectListener(this::onConnect);

    server.addEventListener("game:init", Map.class, (client, data, ack) -> {
      Long userId = authedUserId(client);
      if (userId == null) {
        onConnect(client);
        userId = authedUserId(client);
      }
      if (userId != null) {
        client.joinRoom("user_" + userId);
      }
      client.sendEvent("game:snapshot", engine.getSnapshot(userId));
    });

    server.addEventListener("bet:place", Map.class, (client, data, ack) -> {
      Long userId = requireUser(client, ack);
      if (userId == null) return;
      try {
        int panelId = Integer.parseInt(String.valueOf(data.get("panelId")));
        double amount = Double.parseDouble(String.valueOf(data.get("amount")));
        Double auto = data.get("autoCashout") == null || "null".equals(String.valueOf(data.get("autoCashout")))
            ? null : Double.parseDouble(String.valueOf(data.get("autoCashout")));
        String sessionToken = readSessionToken(data);
        String partnerCode = readStr(data, "partnerCode", "partner_code");
        long gid = readLong(data, "gid");
        Map<String, Object> result = engine.placeBet(userId, panelId, amount, auto, sessionToken, partnerCode, gid);
        if (ack.isAckRequested()) ack.sendAckData(result);
      } catch (Exception e) {
        if (ack.isAckRequested()) {
          ack.sendAckData(Map.of("success", false, "message", "Invalid bet payload"));
        }
      }
    });

    server.addEventListener("bet:cancel", Map.class, (client, data, ack) -> {
      Long userId = requireUser(client, ack);
      if (userId == null) return;
      try {
        int panelId = Integer.parseInt(String.valueOf(data.get("panelId")));
        String sessionToken = readSessionToken(data);
        String partnerCode = readStr(data, "partnerCode", "partner_code");
        long gid = readLong(data, "gid");
        Map<String, Object> result = engine.cancelBet(userId, panelId, sessionToken, partnerCode, gid);
        if (ack.isAckRequested()) ack.sendAckData(result);
      } catch (Exception e) {
        if (ack.isAckRequested()) {
          ack.sendAckData(Map.of("success", false, "message", "Invalid cancel payload"));
        }
      }
    });

    server.addEventListener("bet:cashout", Map.class, (client, data, ack) -> {
      Long userId = requireUser(client, ack);
      if (userId == null) return;
      try {
        int panelId = Integer.parseInt(String.valueOf(data.get("panelId")));
        Map<String, Object> result = engine.cashoutBet(userId + "_" + panelId);
        if (ack.isAckRequested()) ack.sendAckData(result);
      } catch (Exception e) {
        if (ack.isAckRequested()) {
          ack.sendAckData(Map.of("success", false, "message", "Invalid cashout payload"));
        }
      }
    });

    server.addEventListener("chat:message", Map.class, (client, data, ack) -> {
      Long userId = authedUserId(client);
      if (userId == null || data == null || data.get("message") == null) return;
      User user = db.findById(userId);
      if (user == null || user.isBanned != 0) return;
      String msg = String.valueOf(data.get("message")).trim();
      if (msg.isEmpty()) return;
      if (msg.length() > 120) msg = msg.substring(0, 120);
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("id", System.currentTimeMillis() + Math.random());
      out.put("username", user.username);
      out.put("userId", userId);
      out.put("avatar", data.getOrDefault("avatar", "🧑‍✈️"));
      out.put("message", msg);
      out.put("timestamp", LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")));
      server.getBroadcastOperations().sendEvent("chat:broadcast", out);
    });

    socketIOConfig.startServer();
  }

  private void onConnect(SocketIOClient client) {
    if (authedUserId(client) != null) return;
    String token = extractToken(client.getHandshakeData());
    if (token != null) {
      bindUserFromToken(client, token);
    }
  }

  private void bindUserFromToken(SocketIOClient client, String token) {
    if (token == null || token.isBlank()) return;
    try {
      Claims claims = jwt.parse(token);
      long userId = ((Number) claims.get("id")).longValue();
      User user = db.findById(userId);
      if (user == null || user.isBanned != 0) return;
      // Live role from DB (not stale JWT claim)
      client.set("userId", userId);
      client.set("role", user.role);
      client.set("username", user.username);
      client.joinRoom("user_" + userId);
      if ("admin".equals(user.role)) {
        client.joinRoom("admins");
      }
    } catch (Exception ignored) {
      // Spectators may connect without a valid token
    }
  }

  private static String extractToken(HandshakeData data) {
    if (data == null) return null;
    String fromAuth = cleanAuthObject(data.getAuthToken());
    if (fromAuth != null) return fromAuth;
    String q = cleanToken(data.getSingleUrlParam("token"));
    if (q != null) return q;
    if (data.getHttpHeaders() != null) {
      String h = data.getHttpHeaders().get("Authorization");
      if (h != null && h.regionMatches(true, 0, "Bearer ", 0, 7)) {
        return cleanToken(h.substring(7));
      }
    }
    return null;
  }

  private static String cleanAuthObject(Object authObj) {
    if (authObj instanceof Map<?, ?> authMap) {
      return cleanToken(authMap.get("token"));
    }
    return cleanToken(authObj);
  }

  private static String cleanToken(Object raw) {
    if (raw == null) return null;
    String s = String.valueOf(raw).trim();
    if (s.isBlank() || "null".equalsIgnoreCase(s) || "undefined".equalsIgnoreCase(s)
        || "demo_token".equalsIgnoreCase(s)) {
      return null;
    }
    return s;
  }

  private static Long authedUserId(SocketIOClient client) {
    Object v = client.get("userId");
    if (v instanceof Number n) return n.longValue();
    if (v instanceof String s && !s.isBlank()) {
      try { return Long.parseLong(s); } catch (NumberFormatException ignored) { return null; }
    }
    return null;
  }

  private Long requireUser(SocketIOClient client, com.corundumstudio.socketio.AckRequest ack) {
    Long userId = authedUserId(client);
    if (userId == null) {
      onConnect(client);
      userId = authedUserId(client);
    }
    if (userId == null) {
      if (ack != null && ack.isAckRequested()) {
        ack.sendAckData(Map.of("success", false, "message", "Unauthorized — login required"));
      }
      return null;
    }
    return userId;
  }

  private static String readSessionToken(Map data) {
    return readStr(data, "sessionToken", "token");
  }

  private static String readStr(Map data, String... keys) {
    if (data == null) return null;
    for (String k : keys) {
      Object v = data.get(k);
      if (v == null) continue;
      String t = String.valueOf(v).trim();
      if (!t.isBlank() && !"null".equalsIgnoreCase(t)) return t;
    }
    return null;
  }

  private static long readLong(Map data, String key) {
    String s = readStr(data, key);
    if (s == null) return 0L;
    try { return Long.parseLong(s); } catch (NumberFormatException ignored) { return 0L; }
  }
}
