package sync;

import com.fasterxml.jackson.databind.*;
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
import javax.crypto.*;
import javax.crypto.spec.*;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class Client {
  static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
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
  static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();
  static final SecureRandom RNG = new SecureRandom();
  static final BufferedReader INPUT =
      new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
  static final long FILE_LIMIT =
      ContentStore.parseLimit(
          System.getProperty(
              "sync.max-file-mib", System.getenv().getOrDefault("SYNC_MAX_FILE_MIB", "100")));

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
      throw new IllegalArgumentException("Usa https:// o http://127.0.0.1 para pruebas locales");
    return url.replaceAll("/+$", "");
  }

  static HttpRequest.Builder request(Profile p, String path) {
    return HttpRequest.newBuilder(URI.create(server(p.server) + path))
        .timeout(Duration.ofSeconds(10));
  }

  static Me me(Profile p) throws Exception {
    var r =
        HTTP.send(
            request(p, "/v1/me").header("Authorization", "Bearer " + p.token).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());
    if (r.statusCode() == 401)
      throw new SecurityException("Sin autorización. Comprueba si se retiró el equipo.");
    if (r.statusCode() != 200) throw new IOException("Servidor HTTP " + r.statusCode());
    var me = JSON.readValue(r.body(), Me.class);
    if (!me.id.equals(p.id())) throw new SecurityException("Identidad inesperada");
    return me;
  }

  static void join() throws Exception {
    if (Files.exists(CONFIG))
      throw new IllegalStateException("Ya registrado. Usa run o elige otro SYNC_CLIENT_HOME");
    String url = server(prompt("URL del servidor"));
    String name = prompt("Nombre del equipo");
    String folder = prompt("Carpeta dedicada para compartir");
    String code =
        System.console() == null
            ? prompt("Código de invitación (Intro si usas usuario y contraseña)")
            : new String(
                    System.console().readPassword("Código de invitación (Intro si usas usuario) > "))
                .trim();
    String user = null, password = null;
    if (code.isEmpty()) {
      code = null;
      user = prompt("Usuario");
      password =
          System.console() == null
              ? prompt("Contraseña")
              : new String(System.console().readPassword("Contraseña > ")).trim();
      if (user.isEmpty()) throw new IllegalArgumentException("Indica un usuario o un código.");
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
    if (Files.exists(CONFIG)) throw new IllegalStateException("Perfil ya registrado.");
    url = server(url);
    if (folder.isBlank() || !Path.of(folder).isAbsolute())
      throw new IllegalArgumentException("Usa una ruta absoluta.");
    Path dir = Path.of(folder).toAbsolutePath().normalize();
    Files.createDirectories(dir);
    dir = dir.toRealPath();
    if (dir.startsWith(HOME.toRealPath())
        || HOME.toRealPath().startsWith(dir)
        || dir.getParent() == null
        || Files.exists(dir.resolve(".stfolder"))
        || Files.exists(dir.resolve(".sync-root")))
      throw new IllegalArgumentException(
          "Usa otra carpeta, sin solaparla con perfiles o sincronizadores.");
    try (var ls = Files.list(dir)) {
      if (ls.findAny().isPresent()
          && !consent
          && (code != null
              || user != null
              || !"COMPARTIR"
                  .equals(prompt("Se compartirá " + dir + ". Escribe COMPARTIR para aceptar"))))
        throw new IllegalArgumentException(
            "La carpeta contiene datos. Confirma que quieres compartirlos.");
    }
    if (code == null && user == null)
      code =
          System.console() == null
              ? prompt("Código de invitación")
              : new String(System.console().readPassword("Código de invitación > ")).trim();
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
    if (res.statusCode() != 200)
      throw new IOException(
          "Alta rechazada HTTP "
              + res.statusCode()
              + (user != null
                  ? " (usuario o contraseña incorrectos, nombre inválido o demasiados intentos)"
                  : " (código inválido, expirado o nombre duplicado)"));
    var answer = JSON.readTree(res.body());
    // Con usuario y contraseña el servidor firma el token. Con invitación se usa el propio.
    boolean issued = answer.hasNonNull("token");
    if (issued)
      p = new Profile(p.server, p.name, p.root, answer.get("token").asText(), p.publicKey, p.secret);
    save(CONFIG, JSON.writeValueAsBytes(p));
    save(dir.resolve(".sync-root"), p.id().getBytes(StandardCharsets.UTF_8));
    System.out.println(
        "Grupo: "
            + answer.get("group").asText()
            + "\nHuella: "
            + p.id()
            + (issued
                ? "\nEquipo vinculado. Inicia el cliente con run."
                : "\nPendiente de aprobación. Inicia el cliente con run."));
    return p;
  }

  // Clave por dirección y grupo. HKDF-SHA256 con salt de ceros y contexto de protocolo.
  static SecretKeySpec key(Profile p, Peer peer, String group, boolean sending) throws Exception {
    if (!hash(peer.publicKey.getBytes(StandardCharsets.UTF_8)).equals(peer.id)
        || peer.id.equals(p.id())) throw new SecurityException("Identidad de par inválida");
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

  public static void main(String[] args) throws Exception {
    if (args.length > 0 && args[0].equals("help")) {
      System.out.println("tray | web | join | run | status | resolve <ruta-relativa>");
      return;
    }
    if (args.length > 0 && args[0].equals("tray")) {
      // Spring pone java.awt.headless=true salvo que ya esté definido.
      System.setProperty("java.awt.headless", "false");
      System.setProperty("apple.awt.UIElement", "true");
    }
    Files.createDirectories(HOME);
    if (Files.getFileStore(HOME).supportsFileAttributeView("posix"))
      Files.setPosixFilePermissions(
          HOME, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
    String action = args.length == 0 ? "web" : args[0];
    if (action.equals("status")) {
      Profile p = JSON.readValue(CONFIG.toFile(), Profile.class);
      System.out.println("Huella: " + p.id() + "\nCarpeta: " + p.root);
      if (Files.exists(HOME.resolve("status.json")))
        System.out.println(Files.readString(HOME.resolve("status.json")));
      System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(me(p)));
      return;
    }
    try (var channel =
            FileChannel.open(
                HOME.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        var lock = channel.tryLock()) {
      if (lock == null) throw new IllegalStateException("Este perfil ya está activo");
      if (action.equals("join")) {
        join();
        return;
      }
      retention = Retention.load(POLICY);
      if (action.equals("web") || action.equals("tray")) {
        try (var ctx = SpringApplication.run(Client.class, args);
            var ui = new Dashboard()) {
          ui.start();
          // Con "tray", un icono junto al reloj. Sin bandeja disponible sigue como "web".
          try (var tray = action.equals("tray") ? Tray.create(ui.url()) : null) {
            var a = new Agent(ui.ready.get());
            agent = a;
            if (tray != null) tray.attach(a);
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
      if (!action.equals("run")) throw new IllegalArgumentException("Usa help");
      try (var ctx = SpringApplication.run(Client.class, args)) {
        new Agent(p).run();
      }
    }
  }
}
