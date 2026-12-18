package sync;

import tools.jackson.databind.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class Client {
  // Keep the existing JSON format for profiles, registry entries and wire messages.
  static final ObjectMapper JSON =
      tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();
  static final Path HOME =
      Path.of(
              System.getenv()
                  .getOrDefault(
                      "SYNC_CLIENT_HOME", System.getProperty("user.home") + "/.sync-client"))
          .toAbsolutePath()
          .normalize();
  static final Path CONFIG = HOME.resolve("client.json");
  static final Path POLICY = HOME.resolve("retention.json");
  static volatile Retention retention;
  static volatile Agent agent;
  static {
    // Como los navegadores: descarga el certificado intermedio si el servidor no lo envía.
    System.setProperty("com.sun.security.enableAIAcaIssuers", "true");
    // Usa el proxy configurado en el sistema, que puede cambiar al activar o quitar una VPN.
    // Debe fijarse antes de crear el primer cliente HTTP.
    if (System.getProperty("java.net.useSystemProxies") == null)
      System.setProperty("java.net.useSystemProxies", "true");
  }

  static final HttpClient HTTP =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(15))
          .sslContext(Trust.context())
          .build();
  private static final String PROXY_LOGIN =
      "The network proxy asks for a username and password, which this client does not support.";
  static final SecureRandom RNG = new SecureRandom();
  static final BufferedReader INPUT =
      new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
  static final Path SETTINGS = HOME.resolve("settings.json");
  static volatile long FILE_LIMIT =
      ContentStore.parseLimit(
          System.getProperty(
              "sync.max-file-mib", System.getenv().getOrDefault("SYNC_MAX_FILE_MIB", "500")));
  /** Cada cuántos segundos se relee la carpeta entera. Los avisos del sistema son inmediatos. */
  static volatile int checkSeconds = 3600;
  /** Reglas de lo que este equipo no sincroniza. Por defecto ninguna. */
  static volatile List<String> exclude = List.of();
  /** Días que se guarda lo borrado por otros equipos. Con 0 no se borra nunca. */
  static volatile int trashDays = 30;

  /** Ajustes guardados desde la ventana. Tienen prioridad sobre las variables de arranque. */
  record Settings(int maxFileMiB, int checkSeconds, List<String> exclude, Integer trashDays) {
    Settings {
      exclude = exclude == null ? List.of() : List.copyOf(exclude);
      if (trashDays == null) trashDays = 30;
      if (trashDays < 0 || trashDays > 3650)
        throw new IllegalArgumentException("Keep deleted files between 0 and 3650 days.");
      if (maxFileMiB < 1 || maxFileMiB > 4096)
        throw new IllegalArgumentException("Max size must be between 1 and 4096 MB.");
      if (checkSeconds < 10 || checkSeconds > 3600)
        throw new IllegalArgumentException("The check interval must be 10 to 3600 seconds.");
    }

    static Settings current() {
      return new Settings(
          (int) (FILE_LIMIT / ContentStore.MIB),
          Client.checkSeconds,
          Client.exclude,
          Client.trashDays);
    }

    void use() {
      FILE_LIMIT = maxFileMiB * ContentStore.MIB;
      Client.checkSeconds = checkSeconds;
      Client.exclude = exclude;
      Client.trashDays = trashDays;
    }
  }

  record Profile(
      String server, String name, String root, String token, String publicKey, String secret) {
    String id() {
      return hash(publicKey.getBytes(StandardCharsets.UTF_8));
    }
  }

  record Peer(String id, String name, String publicKey) {}

  record Me(String id, boolean approved, String group, List<Peer> peers) {}

  static String hash(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  static byte[] random(int size) {
    byte[] v = new byte[size];
    RNG.nextBytes(v);
    return v;
  }

  static String b64(byte[] bytes) {
    return Base64.getEncoder().encodeToString(bytes);
  }

  static void save(Path file, byte[] bytes) throws IOException {
    Files.createDirectories(file.getParent());
    var temp = Files.createTempFile(file.getParent(), ".sync-tmp-", ".part");
    try {
      Files.write(temp, bytes, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC);
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  /**
   * Igual que {@link #save}, pero sin esperar a que el disco confirme. Para lo que se puede
   * reconstruir si un corte de luz lo deja a medias: el índice y el diario de cada archivo.
   */
  static void saveFast(Path file, byte[] bytes) throws IOException {
    Files.createDirectories(file.getParent());
    var temp = Files.createTempFile(file.getParent(), ".sync-tmp-", ".part");
    try {
      Files.write(temp, bytes);
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  static String prompt(String text) throws Exception {
    System.out.print(text + " > ");
    System.out.flush();
    String s = INPUT.readLine();
    if (s == null) throw new EOFException();
    return s.trim();
  }

  static String server(String url) {
    URI u = URI.create(url);
    if (u.getHost() == null
        || u.getUserInfo() != null
        || u.getQuery() != null
        || u.getFragment() != null
        || !("https".equals(u.getScheme())
            || "http".equals(u.getScheme())
                && Set.of("localhost", "127.0.0.1").contains(u.getHost())))
      throw new IllegalArgumentException("Use https://, or http://127.0.0.1 for local testing");
    return url.replaceAll("/+$", "");
  }

  static HttpRequest.Builder request(Profile p, String path) {
    return HttpRequest.newBuilder(URI.create(server(p.server) + path))
        .timeout(Duration.ofSeconds(20));
  }

  /** El servidor pide que se le cuente lo que se crea, cambia o borra. */
  static volatile boolean reportActivity;

  static Me me(Profile p) throws Exception {
    var r =
        HTTP.send(
            request(p, "/v1/me").header("Authorization", "Bearer " + p.token).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());
    if (r.statusCode() == 401)
      throw new SecurityException("Not authorized. Check whether this device was removed.");
    if (r.statusCode() == 407) throw new IOException(PROXY_LOGIN);
    if (r.statusCode() != 200) throw new IOException("Server HTTP " + r.statusCode());
    var me = JSON.readValue(r.body(), Me.class);
    if (!me.id.equals(p.id())) throw new SecurityException("Unexpected identity");
    reportActivity = r.headers().firstValue("X-Sync-Activity").isPresent();
    return me;
  }

  static void join() throws Exception {
    if (Files.exists(CONFIG))
      throw new IllegalStateException("Already registered. Use run or choose another SYNC_CLIENT_HOME");
    String url = server(prompt("Server URL"));
    String name = prompt("Device name");
    String folder = prompt("Dedicated folder to share");
    String code =
        System.console() == null
            ? prompt("Invitation code (Enter if you use username and password)")
            : new String(
                    System.console().readPassword("Invitation code (Enter if you use a username) > "))
                .trim();
    String user = null, password = null;
    if (code.isEmpty()) {
      code = null;
      user = prompt("Username");
      password =
          System.console() == null
              ? prompt("Password")
              : new String(System.console().readPassword("Password > ")).trim();
      if (user.isEmpty()) throw new IllegalArgumentException("Enter a username or a code.");
    }
    enroll(url, name, folder, code, user, password, false);
  }

  static Profile enroll(
      String url,
      String name,
      String folder,
      String code,
      String user,
      String password,
      boolean consent)
      throws Exception {
    if (Files.exists(CONFIG)) throw new IllegalStateException("Profile already registered.");
    url = server(url);
    if (folder.isBlank() || !Path.of(folder).isAbsolute())
      throw new IllegalArgumentException("Use an absolute path.");
    Path dir = Path.of(folder).toAbsolutePath().normalize();
    Files.createDirectories(dir);
    dir = dir.toRealPath();
    if (dir.startsWith(HOME.toRealPath())
        || HOME.toRealPath().startsWith(dir)
        || dir.getParent() == null
        || Files.exists(dir.resolve(".stfolder"))
        || Files.exists(dir.resolve(".sync-root")))
      throw new IllegalArgumentException(
          "Choose another folder that does not overlap profiles or other sync tools.");
    try (var ls = Files.list(dir)) {
      if (ls.findAny().isPresent()
          && !consent
          && (code != null
              || user != null
              || !"SHARE"
                  .equals(prompt("This folder will be shared: " + dir + ". Type SHARE to accept"))))
        throw new IllegalArgumentException(
            "The folder is not empty. Confirm that you want to share its files.");
    }
    if (code == null && user == null)
      code =
          System.console() == null
              ? prompt("Invitation code")
              : new String(System.console().readPassword("Invitation code > ")).trim();
    var kp = KeyPairGenerator.getInstance("X25519").generateKeyPair();
    var p =
        new Profile(
            url,
            name,
            dir.toString(),
            b64(random(24)),
            b64(kp.getPublic().getEncoded()),
            b64(kp.getPrivate().getEncoded()));
    var body = new LinkedHashMap<String, String>();
    body.put("name", name);
    body.put("tokenHash", hash(p.token.getBytes(StandardCharsets.UTF_8)));
    body.put("publicKey", p.publicKey);
    if (user != null) {
      body.put("user", user);
      body.put("password", password);
    } else body.put("code", code);
    var req =
        request(p, "/v1/join")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)))
            .build();
    var res = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
    if (res.statusCode() == 407) throw new IOException(PROXY_LOGIN);
    if (res.statusCode() != 200)
      throw new IOException(
          "Registration rejected HTTP "
              + res.statusCode()
              + (user != null
                  ? " (wrong username or password, invalid name or too many attempts)"
                  : " (invalid or expired code, or duplicate name)"));
    var answer = JSON.readTree(res.body());
    // Con usuario y contraseña el servidor firma el token. Con invitación se usa el propio.
    boolean issued = answer.hasNonNull("token");
    if (issued)
      p = new Profile(p.server, p.name, p.root, answer.get("token").asString(), p.publicKey, p.secret);
    save(CONFIG, JSON.writeValueAsBytes(p));
    save(dir.resolve(".sync-root"), p.id().getBytes(StandardCharsets.UTF_8));
    System.out.println(
        "Group: "
            + answer.get("group").asString()
            + "\nFingerprint: "
            + p.id()
            + (issued
                ? "\nDevice linked. Start the client with run."
                : "\nPending approval. Start the client with run."));
    return p;
  }

  // Clave por dirección y grupo. HKDF-SHA256 con salt de ceros y contexto de protocolo.
  static SecretKeySpec key(Profile p, Peer peer, String group, boolean sending) throws Exception {
    if (!hash(peer.publicKey.getBytes(StandardCharsets.UTF_8)).equals(peer.id)
        || peer.id.equals(p.id())) throw new SecurityException("Invalid peer identity");
    var kf = KeyFactory.getInstance("X25519");
    var b = Base64.getDecoder();
    var ka = KeyAgreement.getInstance("X25519");
    ka.init(kf.generatePrivate(new PKCS8EncodedKeySpec(b.decode(p.secret))));
    ka.doPhase(kf.generatePublic(new X509EncodedKeySpec(b.decode(peer.publicKey))), true);
    Mac m = Mac.getInstance("HmacSHA256");
    m.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
    byte[] prk = m.doFinal(ka.generateSecret());
    m.init(new SecretKeySpec(prk, "HmacSHA256"));
    m.update(
        ("sync-v2|" + group + "|" + (sending ? p.id() + peer.id : peer.id + p.id()))
            .getBytes(StandardCharsets.UTF_8));
    return new SecretKeySpec(m.doFinal(new byte[] {1}), "AES");
  }

  /** Ejecuta el agente del icono. Un error lo deja desconectado en lugar de cerrar el programa. */
  private static void serve(Tray tray) throws Exception {
    boolean paused = false;
    while (true) {
      Agent a;
      try {
        a = new Agent(tray.ready.get());
      } catch (IOException e) {
        // Por ejemplo, la unidad de la carpeta no está conectada: se espera sin cerrar el programa.
        System.err.println("Could not open the synced folder, retrying: " + e.getMessage());
        Thread.sleep(5000);
        continue;
      }
      a.paused = paused;
      agent = a;
      tray.attach(a);
      try {
        a.run();
      } catch (Exception e) {
        System.err.println("Sync stopped: " + e.getMessage());
        a.paused = true;
        while (a.paused && !a.stopped) Thread.sleep(300);
        paused = false;
      }
      a.index.watcher.close();
      if (a.stopped) {
        paused = a.paused;
        tray.applyChange();
      }
    }
  }

  /**
   * Desvincula el equipo para registrarlo con otra cuenta o carpeta. Los archivos compartidos se
   * quedan donde están y el estado del perfil se aparta en lugar de borrarse.
   */
  static void unlink(Profile p) throws IOException {
    var backup = HOME.resolve("anterior-" + System.currentTimeMillis());
    Files.createDirectories(backup);
    for (var item :
        List.of(
            "client.json", "index", "objects", "partial", "pending.json", "conflicts",
            "status.json", "account", "excluded.json", "sequence")) {
      var from = HOME.resolve(item);
      if (Files.exists(from)) Files.move(from, backup.resolve(item));
    }
    var marker = Path.of(p.root()).resolve(".sync-root");
    if (Files.exists(marker) && Files.readString(marker).equals(p.id())) Files.delete(marker);
  }

  public static void main(String[] args) throws Exception {
    if (args.length > 0 && args[0].equals("help")) {
      System.out.println("tray | web | join | run | status | update | resolve <relative-path>");
      return;
    }
    Updater.launchArgs = args;
    // El proceso auxiliar de una actualización: no toca el perfil ni arranca nada más.
    if (args.length > 5 && args[0].equals("apply-update")) {
      Updater.apply(args);
      return;
    }
    String action = args.length == 0 ? "tray" : args[0];
    if (action.equals("tray")) {
      // Spring pone java.awt.headless=true salvo que ya esté definido.
      System.setProperty("java.awt.headless", "false");
      System.setProperty("apple.awt.UIElement", "true");
    }
    Files.createDirectories(HOME);
    if (Files.getFileStore(HOME).supportsFileAttributeView("posix"))
      Files.setPosixFilePermissions(
          HOME, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
    if (action.equals("update")) {
      var release = Updater.latest();
      if (release == null || !Updater.newer(release.version(), Updater.current())) {
        System.out.println("Team Sync " + Updater.current() + " is the latest version.");
        return;
      }
      if (!Updater.supported()) throw new IllegalStateException("Updates only work from team-sync.jar");
      System.out.println("Downloading " + release.version() + "…");
      var jar = Updater.download(release, p -> {});
      // Sin reabrir: quien la lanza decide si vuelve a arrancar el cliente.
      Updater.restartInto(jar, false);
      System.out.println("Version " + release.version() + " will replace this one when this command ends.");
      return;
    }
    if (action.equals("status")) {
      Profile p = JSON.readValue(CONFIG.toFile(), Profile.class);
      System.out.println("Fingerprint: " + p.id() + "\nFolder: " + p.root);
      if (Files.exists(HOME.resolve("status.json")))
        System.out.println(Files.readString(HOME.resolve("status.json")));
      System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(me(p)));
      return;
    }
    try (var channel =
            FileChannel.open(
                HOME.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        var lock = channel.tryLock()) {
      if (lock == null) throw new IllegalStateException("This profile is already running");
      if (action.equals("join")) {
        join();
        return;
      }
      retention = Retention.load(POLICY);
      if (Files.exists(SETTINGS)) JSON.readValue(SETTINGS.toFile(), Settings.class).use();
      if (action.equals("web") || action.equals("tray")) {
        try (var ctx = SpringApplication.run(Client.class, args)) {
          // Con "tray" todo se hace en la ventana del icono. Sin bandeja sigue como "web".
          if (action.equals("tray")) {
            var ready = new CompletableFuture<Profile>();
            if (Files.exists(CONFIG))
              ready.complete(JSON.readValue(CONFIG.toFile(), Profile.class));
            try (var tray = Tray.create(ready)) {
              if (tray != null) {
                serve(tray);
                return;
              }
            }
          }
          try (var ui = new Dashboard()) {
            ui.start();
            var a = new Agent(ui.ready.get());
            agent = a;
            a.run();
          }
        }
        return;
      }
      var p = JSON.readValue(CONFIG.toFile(), Profile.class);
      if (action.equals("resolve") && args.length == 2) {
        new Index(p).resolve(args[1]);
        return;
      }
      if (!action.equals("run")) throw new IllegalArgumentException("Use help");
      try (var ctx = SpringApplication.run(Client.class, args)) {
        new Agent(p).run();
      }
    }
  }
}
