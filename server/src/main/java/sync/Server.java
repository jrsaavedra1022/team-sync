package sync;

import com.fasterxml.jackson.databind.*;
import java.net.URI;
import java.net.http.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.*;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.BinaryWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@SpringBootApplication
@RestController
@EnableWebSocket
public class Server implements WebSocketConfigurer {
  static final ObjectMapper JSON = new ObjectMapper();
  static final Path HOME =
      Path.of(
              System.getenv()
                  .getOrDefault(
                      "SYNC_SERVER_HOME", System.getProperty("user.home") + "/.sync-server"))
          .toAbsolutePath()
          .normalize();
  static final Path
      ADMIN =
          Path.of(
              System.getenv()
                  .getOrDefault("SYNC_ADMIN_FILE", HOME.resolve("admin.key").toString())),
      DB = HOME.resolve("registry.json");
  static final SecureRandom RNG = new SecureRandom();
  static final int LIMIT = 320 * 1024;
  static FileLock lock;

  record Device(
      String id, String name, String group, String publicKey, String tokenHash, boolean approved) {}

  record Invite(String group, long expires) {}

  record Registry(Map<String, Device> devices, Map<String, Invite> invites) {}

  record Join(String code, String name, String publicKey, String tokenHash) {}

  record Peer(String id, String name, String publicKey) {}

  record Stats(int files, int pending, int conflicts, int skipped, long reportedAt) {}

  record Info(
      String id, String name, String group, boolean approved, boolean online, Stats lastReport) {}

  private final Map<String, Stats> reports = new ConcurrentHashMap<>();
  private final Map<String, WebSocketSession> online = new ConcurrentHashMap<>();
  private volatile Registry registry;
  private String admin;

  static String random() {
    byte[] bytes = new byte[24];
    RNG.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  static String hash(String s) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static void check(boolean ok, HttpStatus status) {
    if (!ok) throw new ResponseStatusException(status);
  }

  static String label(String x) {
    check(x != null && x.matches("[\\p{L}0-9][\\p{L}0-9 ._-]{0,47}"), HttpStatus.BAD_REQUEST);
    return x;
  }

  static void write(Path file, byte[] data) throws Exception {
    Path temp = Files.createTempFile(HOME, "save-", ".tmp");
    try {
      Files.write(temp, data, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC);
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  static void restrict(Path dir) throws Exception {
    if (Files.getFileStore(dir).supportsFileAttributeView("posix"))
      Files.setPosixFilePermissions(
          dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
  }

  private final WebAdmin web;

  public Server(WebAdmin web) throws Exception {
    this.web = web;
    Files.createDirectories(HOME);
    restrict(HOME);
    lock =
        FileChannel.open(HOME.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            .tryLock();
    if (lock == null)
      throw new IllegalStateException("Ya hay otro servidor usando este directorio.");
    if (ADMIN.equals(HOME.resolve("admin.key")) && !Files.exists(ADMIN))
      write(ADMIN, random().getBytes(StandardCharsets.UTF_8));
    admin = Files.readString(ADMIN).trim();
    if (!admin.matches("[A-Za-z0-9_-]{32}"))
      throw new IllegalStateException("Clave administrativa inválida");
    registry =
        Files.exists(DB)
            ? JSON.readValue(DB.toFile(), Registry.class)
            : new Registry(Map.of(), Map.of());
  }

  static String auth(String h) {
    check(h != null && h.startsWith("Bearer ") && h.length() == 39, HttpStatus.UNAUTHORIZED);
    return h.substring(7);
  }

  void isAdmin(String h) {
    String token = auth(h);
    check(
        MessageDigest.isEqual(
                admin.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))
            || web.valid(token),
        HttpStatus.UNAUTHORIZED);
  }

  Device device(String h) {
    String digest = hash(auth(h));
    return registry.devices.values().stream()
        .filter(d -> d.tokenHash.equals(digest))
        .findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
  }

  void persist(Map<String, Device> devices, Map<String, Invite> invites) throws Exception {
    var next = new Registry(Map.copyOf(devices), Map.copyOf(invites));
    write(DB, JSON.writeValueAsBytes(next));
    registry = next;
  }

  @PostMapping("/v1/invites")
  synchronized Map<String, Object> invite(
      @RequestHeader("Authorization") String h, @RequestParam String group) throws Exception {
    isAdmin(h);
    String code = random();
    long until = System.currentTimeMillis() + 600000;
    var all = new HashMap<>(registry.invites);
    all.values().removeIf(i -> i.expires < System.currentTimeMillis());
    all.put(hash(code), new Invite(label(group), until));
    persist(registry.devices, all);
    return Map.of("code", code, "expires", until);
  }

  @PostMapping("/v1/join")
  synchronized Map<String, String> join(@RequestBody Join j) throws Exception {
    check(
        j.code != null
            && j.code.length() == 32
            && j.tokenHash != null
            && j.tokenHash.matches("[a-f0-9]{64}")
            && j.publicKey != null
            && j.publicKey.length() == 60,
        HttpStatus.BAD_REQUEST);
    String id = hash(j.publicKey);
    var invites = new HashMap<>(registry.invites);
    Invite inv = invites.remove(hash(j.code));
    check(inv != null && inv.expires > System.currentTimeMillis(), HttpStatus.FORBIDDEN);
    try {
      var k =
          KeyFactory.getInstance("X25519")
              .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(j.publicKey)));
      if (!Base64.getEncoder().encodeToString(k.getEncoded()).equals(j.publicKey))
        throw new IllegalArgumentException();
    } catch (Exception e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
    check(
        !registry.devices.containsKey(id)
            && registry.devices.values().stream()
                .noneMatch(
                    d ->
                        d.tokenHash.equals(j.tokenHash)
                            || d.group.equals(inv.group) && d.name.equalsIgnoreCase(j.name)),
        HttpStatus.CONFLICT);
    var devices = new HashMap<>(registry.devices);
    devices.put(id, new Device(id, label(j.name), inv.group, j.publicKey, j.tokenHash, false));
    persist(devices, invites);
    return Map.of("id", id, "group", inv.group);
  }

  @GetMapping("/v1/devices")
  List<Info> devices(@RequestHeader("Authorization") String h) {
    isAdmin(h);
    return registry.devices.values().stream()
        .map(
            d ->
                new Info(
                    d.id, d.name, d.group, d.approved, online.containsKey(d.id), reports.get(d.id)))
        .toList();
  }

  @PostMapping("/v1/devices/{id}/approve")
  synchronized Info approve(@RequestHeader("Authorization") String h, @PathVariable String id)
      throws Exception {
    isAdmin(h);
    var devices = new HashMap<>(registry.devices);
    Device d = devices.get(id);
    check(d != null, HttpStatus.NOT_FOUND);
    devices.put(id, new Device(id, d.name, d.group, d.publicKey, d.tokenHash, true));
    persist(devices, registry.invites);
    return new Info(id, d.name, d.group, true, online.containsKey(id), reports.get(id));
  }

  @DeleteMapping("/v1/devices/{id}")
  synchronized void revoke(@RequestHeader("Authorization") String h, @PathVariable String id)
      throws Exception {
    isAdmin(h);
    var devices = new HashMap<>(registry.devices);
    devices.remove(id);
    persist(devices, registry.invites);
    reports.remove(id);
    var s = online.remove(id);
    if (s != null) s.close(CloseStatus.POLICY_VIOLATION);
  }

  @PutMapping("/v1/me/status")
  void status(@RequestHeader("Authorization") String h, @RequestBody Stats stats) {
    var d = device(h);
    check(d.approved, HttpStatus.FORBIDDEN);
    check(
        Math.min(Math.min(stats.files, stats.pending), Math.min(stats.conflicts, stats.skipped))
            >= 0,
        HttpStatus.BAD_REQUEST);
    reports.put(
        d.id,
        new Stats(
            stats.files,
            stats.pending,
            stats.conflicts,
            stats.skipped,
            System.currentTimeMillis()));
  }

  @GetMapping("/v1/me")
  Map<String, Object> me(@RequestHeader("Authorization") String h) {
    var me = device(h);
    return Map.of(
        "id",
        me.id,
        "approved",
        me.approved,
        "group",
        me.group,
        "peers",
        registry.devices.values().stream()
            .filter(
                d ->
                    me.approved
                        && d.approved
                        && d.group.equals(me.group)
                        && !d.id.equals(me.id)
                        && online.containsKey(d.id))
            .map(d -> new Peer(d.id, d.name, d.publicKey))
            .toList());
  }

  @Bean
  ServletServerContainerFactoryBean wsLimits() {
    var b = new ServletServerContainerFactoryBean();
    b.setMaxBinaryMessageBufferSize(LIMIT);
    b.setMaxTextMessageBufferSize(1024);
    return b;
  }

  public void registerWebSocketHandlers(WebSocketHandlerRegistry handlers) {
    handlers
        .addHandler(new Relay(), "/v2/link")
        .addInterceptors(
            new HandshakeInterceptor() {
              public boolean beforeHandshake(
                  ServerHttpRequest req,
                  ServerHttpResponse res,
                  WebSocketHandler handler,
                  Map<String, Object> attrs) {
                try {
                  var d = device(req.getHeaders().getFirst("Authorization"));
                  if (d.approved) {
                    attrs.put("device", d);
                    return true;
                  }
                } catch (ResponseStatusException ignored) {
                }
                res.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
              }

              public void afterHandshake(
                  ServerHttpRequest r, ServerHttpResponse s, WebSocketHandler h, Exception e) {}
            });
  }

  // Solo conoce origen y destino. No hay cola, archivos ni almacenamiento de mensajes.
  class Relay extends BinaryWebSocketHandler {
    Device owner(WebSocketSession s) {
      return (Device) s.getAttributes().get("device");
    }

    public void afterConnectionEstablished(WebSocketSession s) throws Exception {
      var d = owner(s);
      if (!d.equals(registry.devices.get(d.id))) {
        s.close();
        return;
      }
      var old = online.put(d.id, s);
      if (old != null) old.close();
    }

    public void afterConnectionClosed(WebSocketSession s, CloseStatus status) {
      online.remove(owner(s).id, s);
    }

    protected void handleBinaryMessage(WebSocketSession s, BinaryMessage m) throws Exception {
      Device from = owner(s);
      var buf = m.getPayload();
      if (buf.remaining() < 92
          || buf.remaining() > LIMIT
          || online.get(from.id) != s
          || !from.equals(registry.devices.get(from.id))) {
        s.close(CloseStatus.POLICY_VIOLATION);
        return;
      }
      byte[] target = new byte[64];
      buf.get(target);
      var dest = online.get(new String(target, StandardCharsets.US_ASCII));
      if (dest == null || dest == s) return;
      Device to = owner(dest);
      if (!to.equals(registry.devices.get(to.id)) || !to.group.equals(from.group)) return;
      byte[] frame = new byte[64 + buf.remaining()];
      System.arraycopy(from.id.getBytes(StandardCharsets.US_ASCII), 0, frame, 0, 64);
      buf.get(frame, 64, buf.remaining());
      synchronized (dest) {
        if (dest.isOpen()) dest.sendMessage(new BinaryMessage(frame));
      }
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 0 || args[0].startsWith("--") || args[0].equals("run")) {
      var app = SpringApplication.run(Server.class, args);
      System.out.println(
          "Servidor activo en puerto "
              + app.getEnvironment().getProperty("local.server.port")
              + " | Registro: "
              + HOME);
      return;
    }
    if (args[0].equals("help") || (!args[0].equals("list") && args.length < 2)) {
      System.out.println("run | invite GRUPO | list | approve ID | revoke ID");
      return;
    }
    String base = System.getenv().getOrDefault("SYNC_ADMIN_URL", "http://127.0.0.1:8787");
    URI u = URI.create(base);
    if (!"https".equals(u.getScheme()) && !Set.of("localhost", "127.0.0.1").contains(u.getHost()))
      throw new IllegalArgumentException("Usa HTTPS");
    String path =
        switch (args[0]) {
          case "invite" ->
              "/v1/invites?group=" + java.net.URLEncoder.encode(args[1], StandardCharsets.UTF_8);
          case "list" -> "/v1/devices";
          case "approve", "revoke" -> {
            if (!args[1].matches("[a-f0-9]{64}"))
              throw new IllegalArgumentException("Usa la huella completa");
            yield "/v1/devices/" + args[1] + (args[0].equals("approve") ? "/approve" : "");
          }
          default ->
              throw new IllegalArgumentException(
                  "run | invite GRUPO | list | approve ID | revoke ID");
        };
    var request =
        HttpRequest.newBuilder(URI.create(base + path))
            .header("Authorization", "Bearer " + Files.readString(ADMIN).trim())
            .method(
                args[0].equals("list") ? "GET" : args[0].equals("revoke") ? "DELETE" : "POST",
                HttpRequest.BodyPublishers.noBody())
            .build();
    var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200)
      throw new IllegalStateException("HTTP " + response.statusCode());
    if (args[0].equals("invite"))
      System.out.println(JSON.readTree(response.body()).get("code").asText());
    else
      System.out.println(
          response.body().isBlank()
              ? "Equipo retirado"
              : JSON.readTree(response.body()).toPrettyString());
  }
}
