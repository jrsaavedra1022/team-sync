package sync;

import static sync.Client.*;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Local control plane. Each process generates a new capability carried only in the URL fragment.
 */
final class Dashboard implements AutoCloseable {
  private final String key = Base64.getUrlEncoder().withoutPadding().encodeToString(random(32));
  private final HttpServer http;
  private final String host;
  final CompletableFuture<Profile> ready = new CompletableFuture<>();

  Dashboard() throws IOException {
    int port = Integer.parseInt(System.getenv().getOrDefault("SYNC_UI_PORT", "0"));
    http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 8);
    host = "127.0.0.1:" + http.getAddress().getPort();
    http.createContext("/", this::handle);
  }

  String url() {
    return "http://" + host + "/#" + key;
  }

  void start() throws Exception {
    if (Files.exists(CONFIG)) ready.complete(JSON.readValue(CONFIG.toFile(), Profile.class));
    Files.deleteIfExists(HOME.resolve("status.json"));
    http.start();
    System.out.println(
        "Panel local privado (no compartas este enlace): http://" + host + "/#" + key);
  }

  record Form(
      String server,
      String name,
      String folder,
      String code,
      String user,
      String password,
      boolean consent) {}

  private static boolean validCredentials(Form f) {
    if (f.user != null && !f.user.isBlank())
      return f.password != null && !f.password.isEmpty() && f.password.length() <= 256;
    return f.code != null && f.code.matches("[A-Za-z0-9_-]{32}");
  }

  private void reply(HttpExchange ex, int status, Object data) throws IOException {
    byte[] b;
    if (data instanceof byte[] bytes) b = bytes;
    else {
      ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
      b = JSON.writeValueAsBytes(data);
    }
    ex.sendResponseHeaders(status, b.length);
    ex.getResponseBody().write(b);
  }

  private void handle(HttpExchange ex) throws IOException {
    try (ex) {
      var headers = ex.getRequestHeaders();
      var out = ex.getResponseHeaders();
      out.set("Cache-Control", "no-store");
      out.set("Referrer-Policy", "no-referrer");
      out.set("X-Content-Type-Options", "nosniff");
      out.set(
          "Content-Security-Policy",
          "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none';"
              + " object-src 'none'");
      String origin = headers.getFirst("Origin");
      if (!host.equals(headers.getFirst("Host"))
          || origin != null && !origin.equals("http://" + host)) {
        reply(ex, 403, "Origen rechazado");
        return;
      }
      String path = ex.getRequestURI().getPath();
      boolean get = "GET".equals(ex.getRequestMethod());
      if (get && Set.of("/", "/ui.css", "/ui.js").contains(path)) {
        out.set(
            "Content-Type",
            switch (path) {
              case "/" -> "text/html; charset=utf-8";
              case "/ui.css" -> "text/css";
              default -> "text/javascript";
            });
        try (var in =
            Dashboard.class.getResourceAsStream(
                "/panel" + (path.equals("/") ? "/index.html" : path))) {
          reply(ex, 200, in.readAllBytes());
        }
        return;
      }
      if (!("Bearer " + key).equals(headers.getFirst("Authorization"))) {
        reply(ex, 403, "Abre el enlace privado de la consola.");
        return;
      }
      if (get && path.equals("/api/status")) {
        var p = ready.getNow(null);
        var status = HOME.resolve("status.json");
        var result = new LinkedHashMap<String, Object>();
        result.put("retention", retention);
        result.put("limit", FILE_LIMIT / ContentStore.MIB);
        var running = Client.agent;
        result.put("paused", running != null && running.paused);
        if (p != null) {
          result.put(
              "device",
              Map.of("name", p.name(), "id", p.id(), "root", p.root(), "server", p.server()));
          if (Files.exists(status)) result.put("status", JSON.readTree(Files.readAllBytes(status)));
        }
        reply(ex, 200, result);
        return;
      }
      if (!"POST".equals(ex.getRequestMethod())
          || !"application/json".equals(headers.getFirst("Content-Type"))) {
        reply(ex, 405, "Acción inválida");
        return;
      }
      byte[] body = ex.getRequestBody().readNBytes(8193);
      if (body.length > 8192) {
        reply(ex, 413, "Datos demasiado largos");
        return;
      }
      try {
        if (path.equals("/api/join") && !ready.isDone()) {
          var f = JSON.readValue(body, Form.class);
          if (f == null
              || f.server == null
              || f.name == null
              || f.folder == null
              || !validCredentials(f))
            throw new IllegalArgumentException("Indica usuario y contraseña, o un código válido.");
          boolean login = f.user != null && !f.user.isBlank();
          ready.complete(
              enroll(
                  f.server,
                  f.name,
                  f.folder,
                  login ? null : f.code,
                  login ? f.user.trim() : null,
                  login ? f.password : null,
                  f.consent));
        } else if (Set.of("/api/pause", "/api/resume", "/api/sync").contains(path)) {
          var running = Client.agent;
          if (running == null) throw new IllegalArgumentException("Este equipo aún no está vinculado.");
          switch (path) {
            case "/api/pause" -> running.paused = true;
            case "/api/resume" -> running.paused = false;
            default -> {
              if (running.paused) throw new IllegalArgumentException("Reanuda la sincronización primero.");
              running.syncNow = true;
            }
          }
        } else if (path.equals("/api/retention")) {
          Retention policy =
              JSON.readerFor(Retention.class)
                  .with(
                      com.fasterxml.jackson.databind.DeserializationFeature
                          .FAIL_ON_MISSING_CREATOR_PROPERTIES)
                  .with(
                      com.fasterxml.jackson.databind.DeserializationFeature
                          .FAIL_ON_NULL_FOR_PRIMITIVES)
                  .readValue(body);
          if (policy == null) throw new IllegalArgumentException();
          save(POLICY, JSON.writeValueAsBytes(policy));
          retention = policy;
        } else {
          reply(ex, 409, "Acción no disponible.");
          return;
        }
      } catch (Exception e) {
        reply(
            ex,
            400,
            e instanceof IllegalArgumentException && e.getMessage() != null
                ? e.getMessage()
                : "Revisa los valores, la carpeta, el servidor y la invitación.");
        return;
      }
      reply(ex, 200, "Guardado");
    }
  }

  public void close() {
    http.stop(0);
  }
}
