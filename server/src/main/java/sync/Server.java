package sync;

import tools.jackson.databind.*;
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
  // Keep the existing JSON format for profiles, registry entries and wire messages.
  static final ObjectMapper JSON =
      tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();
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

  record Join(
      String code, String name, String publicKey, String tokenHash, String user, String password) {}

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
    if (Config.enabled()) {
      // Modo declarativo: nada persiste. La clave de la CLI es opcional y puede ser efímera.
      Config.live();
      admin = Files.exists(ADMIN) ? Files.readString(ADMIN).trim() : random();
      registry = new Registry(Map.of(), Map.of());
    } else {
      if (ADMIN.equals(HOME.resolve("admin.key")) && !Files.exists(ADMIN))
        write(ADMIN, random().getBytes(StandardCharsets.UTF_8));
      admin = Files.readString(ADMIN).trim();
      registry =
          Files.exists(DB)
              ? JSON.readValue(DB.toFile(), Registry.class)
              : new Registry(Map.of(), Map.of());
    }
    if (!admin.matches("[A-Za-z0-9_-]{32}"))
      throw new IllegalStateException("Clave administrativa inválida");
    var sweeper =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              var t = new Thread(r, "sweeper");
              t.setDaemon(true);
              return t;
            });
    sweeper.scheduleWithFixedDelay(this::sweep, 10, 10, TimeUnit.SECONDS);
  }

  /** Cierra las sesiones cuyo permiso ya no está en el registro o en el archivo de configuración. */
  void sweep() {
    for (var s : List.copyOf(online.values())) {
      try {
        if (!allowed(s)) s.close(CloseStatus.POLICY_VIOLATION);
      } catch (Exception ignored) {
      }
    }
  }

  static Device deviceOf(WebSocketSession s) {
    return (Device) s.getAttributes().get("device");
  }

  boolean allowed(WebSocketSession s) {
    var d = deviceOf(s);
    if (!Config.enabled()) return d.equals(registry.devices.get(d.id));
    return Config.live().valid((Config.Member) s.getAttributes().get("member"));
  }

  static String auth(String h) {
    check(
        h != null && h.startsWith("Bearer ") && h.length() >= 39 && h.length() <= 220,
        HttpStatus.UNAUTHORIZED);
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
    if (Config.enabled()) {
      var m =
          Config.live()
              .member(auth(h))
              .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
      return new Device(m.id(), m.user(), m.group(), "", "", true);
    }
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

  /** Con configuración declarativa los equipos se gestionan editando el archivo. */
  static void imperative() {
    check(!Config.enabled(), HttpStatus.CONFLICT);
  }

  static void checkKey(String publicKey) {
    try {
      var k =
          KeyFactory.getInstance("X25519")
              .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)));
      if (publicKey == null
          || publicKey.length() != 60
          || !Base64.getEncoder().encodeToString(k.getEncoded()).equals(publicKey))
        throw new IllegalArgumentException();
    } catch (Exception e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
  }

  private final Map<String, Deque<Long>> failures = new HashMap<>();

  private synchronized void throttle(String user) {
    long cut = System.currentTimeMillis() - 60000;
    if (failures.size() > 2000) failures.clear();
    var all = failures.computeIfAbsent("*", k -> new ArrayDeque<>());
    var mine = failures.computeIfAbsent("u:" + user, k -> new ArrayDeque<>());
    all.removeIf(t -> t <= cut);
    mine.removeIf(t -> t <= cut);
    check(all.size() < 60 && mine.size() < 8, HttpStatus.TOO_MANY_REQUESTS);
  }

  private synchronized void failed(String user) {
    long now = System.currentTimeMillis();
    failures.computeIfAbsent("*", k -> new ArrayDeque<>()).add(now);
    failures.computeIfAbsent("u:" + user, k -> new ArrayDeque<>()).add(now);
  }

  @PostMapping("/v1/invites")
  synchronized Map<String, Object> invite(
      @RequestHeader("Authorization") String h, @RequestParam String group) throws Exception {
    isAdmin(h);
    imperative();
    String code = random();
    long until = System.currentTimeMillis() + 600000;
    var all = new HashMap<>(registry.invites);
    all.values().removeIf(i -> i.expires < System.currentTimeMillis());
    all.put(hash(code), new Invite(label(group), until));
    persist(registry.devices, all);
    return Map.of("code", code, "expires", until);
  }

  @PostMapping("/v1/join")
  Map<String, String> join(@RequestBody Join j) throws Exception {
    return Config.enabled() ? joinWithPassword(j) : joinWithInvite(j);
  }

  /** Usuario y contraseña del archivo de configuración. No se guarda nada: se devuelve un token. */
  Map<String, String> joinWithPassword(Join j) throws Exception {
    check(
        j.user != null
            && j.user.length() <= 64
            && j.password != null
            && !j.password.isEmpty()
            && j.password.length() <= 256
            && j.publicKey != null,
        HttpStatus.BAD_REQUEST);
    label(j.name);
    checkKey(j.publicKey);
    throttle(j.user);
    var cfg = Config.live();
    var found = cfg.login(j.user, j.password.toCharArray());
    if (found.isEmpty()) {
      failed(j.user);
      throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    String id = hash(j.publicKey);
    String token = cfg.issue(id, found.get());
    check(cfg.member(token).isPresent(), HttpStatus.FORBIDDEN);
    return Map.of("id", id, "group", found.get().group(), "token", token);
  }

  synchronized Map<String, String> joinWithInvite(Join j) throws Exception {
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
    checkKey(j.publicKey);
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
    if (Config.enabled())
      return online.values().stream()
          .map(
              x -> {
                var d = deviceOf(x);
                var m = (Config.Member) x.getAttributes().get("member");
                return new Info(
                    d.id, m.user() + " / " + d.name, d.group, true, true, reports.get(d.id));
              })
          .toList();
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
    imperative();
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
    imperative();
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

  @PostMapping("/v1/me/activity")
  void activity(
      @RequestHeader("Authorization") String h, @RequestBody List<ActivityLog.Event> events) {
    var d = device(h);
    check(ActivityLog.ENABLED && d.approved, HttpStatus.FORBIDDEN);
    check(ActivityLog.valid(events), HttpStatus.BAD_REQUEST);
    String user = d.name, name = d.name;
    if (Config.enabled()) {
      // Con usuarios, el nombre del equipo solo se conoce mientras está conectado.
      var session = online.get(d.id);
      name = session == null ? "" : deviceOf(session).name;
    }
    ActivityLog.add(user, name, d.group, events);
  }

  @GetMapping("/v1/me")
  Map<String, Object> me(
      @RequestHeader("Authorization") String h, jakarta.servlet.http.HttpServletResponse response) {
    var me = device(h);
    // En una cabecera para que los clientes anteriores no se vean afectados.
    if (ActivityLog.ENABLED) response.setHeader("X-Sync-Activity", "on");
    return Map.of(
        "id",
        me.id,
        "approved",
        me.approved,
        "group",
        me.group,
        "peers",
        Config.enabled()
            ? online.values().stream()
                .map(Server::deviceOf)
                .filter(d -> d.group.equals(me.group) && !d.id.equals(me.id))
                .map(d -> new Peer(d.id, d.name, d.publicKey))
                .toList()
            : registry.devices.values().stream()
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
                  String header = req.getHeaders().getFirst("Authorization");
                  var d = device(header);
                  if (d.approved && Config.enabled()) {
                    var cfg = Config.live();
                    var m = cfg.member(auth(header)).orElseThrow();
                    String key = req.getHeaders().getFirst("X-Sync-Key");
                    check(key != null && hash(key).equals(d.id), HttpStatus.FORBIDDEN);
                    checkKey(key);
                    String name = label(req.getHeaders().getFirst("X-Sync-Name"));
                    long others =
                        online.values().stream()
                            .filter(
                                x ->
                                    m.user()
                                            .equals(
                                                ((Config.Member) x.getAttributes().get("member"))
                                                    .user())
                                        && !deviceOf(x).id.equals(d.id))
                            .count();
                    check(others < cfg.maxDevices, HttpStatus.FORBIDDEN);
                    attrs.put("member", m);
                    attrs.put("device", new Device(d.id, name, d.group, key, "", true));
                    return true;
                  }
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
      if (!allowed(s)) {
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
          || !allowed(s)) {
        s.close(CloseStatus.POLICY_VIOLATION);
        return;
      }
      byte[] target = new byte[64];
      buf.get(target);
      var dest = online.get(new String(target, StandardCharsets.US_ASCII));
      if (dest == null || dest == s) return;
      Device to = owner(dest);
      if (!allowed(dest) || !to.group.equals(from.group)) return;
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
              + (Config.enabled()
                  ? " | Configuración declarativa: "
                      + Config.live().userCount()
                      + " usuarios, sin estado en disco"
                  : " | Registro: " + HOME));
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
    if (response.statusCode() == 409)
      throw new IllegalStateException(
          "El servidor usa configuración declarativa: edita el archivo SYNC_CONFIG.");
    if (response.statusCode() != 200)
      throw new IllegalStateException("HTTP " + response.statusCode());
    if (args[0].equals("invite"))
      System.out.println(JSON.readTree(response.body()).get("code").asString());
    else
      System.out.println(
          response.body().isBlank()
              ? "Equipo retirado"
              : JSON.readTree(response.body()).toPrettyString());
  }
}
