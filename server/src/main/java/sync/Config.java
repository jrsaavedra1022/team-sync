package sync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Configuración declarativa del servidor. Es de solo lectura: el servidor nunca la escribe. Con
 * ella no hace falta guardar equipos, invitaciones ni aprobaciones, así que un pod efímero puede
 * reiniciarse en cualquier momento. Los tokens están firmados con HMAC y se validan contra el
 * archivo en cada petición. Quitar un usuario del archivo corta su acceso.
 */
final class Config {
  record User(String user, String passwordHash, long epoch) {}

  record Group(String name, List<User> users) {}

  record Admin(String user, String passwordHash) {}

  record Data(
      String secret,
      Admin admin,
      Integer maxDevicesPerUser,
      List<Group> groups,
      List<String> blockedDevices) {}

  /** Identidad verificada de un token. */
  record Member(String id, String user, String group, long epoch) {}

  record Found(String group, User user) {}

  static final Path FILE =
      System.getenv("SYNC_CONFIG") == null ? null : Path.of(System.getenv("SYNC_CONFIG"));
  static final String PREFIX = "st1.";
  private static final String HASH = "[0-9a-f]{32}:[0-9a-f]{64}";
  private static final String DUMMY = "0".repeat(32) + ":" + "0".repeat(64);

  final Admin admin;
  final int maxDevices;
  private final byte[] secret;
  private final Map<String, Found> users = new HashMap<>();
  private final Set<String> blocked;

  Config(Data d) {
    if (d == null || d.secret == null || d.secret.length() < 32)
      throw new IllegalArgumentException("secret: usa al menos 32 caracteres aleatorios");
    secret = d.secret.getBytes(StandardCharsets.UTF_8);
    maxDevices = d.maxDevicesPerUser == null ? 3 : d.maxDevicesPerUser;
    if (maxDevices < 1 || maxDevices > 16)
      throw new IllegalArgumentException("maxDevicesPerUser: de 1 a 16");
    if (d.admin != null) {
      if (d.admin.user == null
          || d.admin.user.isBlank()
          || d.admin.passwordHash == null
          || !d.admin.passwordHash.matches(HASH))
        throw new IllegalArgumentException("admin: usuario y passwordHash inválidos");
    }
    admin = d.admin;
    var names = new HashSet<String>();
    for (Group g : Optional.ofNullable(d.groups).orElse(List.of())) {
      if (g == null || g.name == null || !g.name.matches("[\\p{L}0-9][\\p{L}0-9 ._-]{0,47}"))
        throw new IllegalArgumentException("Nombre de grupo inválido");
      if (!names.add(g.name.toLowerCase(Locale.ROOT)))
        throw new IllegalArgumentException("Grupo repetido: " + g.name);
      for (User u : Optional.ofNullable(g.users).orElse(List.of())) {
        if (u == null || u.user == null || !u.user.matches("[a-z0-9][a-z0-9._-]{0,31}"))
          throw new IllegalArgumentException(
              "Usuario inválido en " + g.name + ": usa minúsculas, números, punto, guion");
        if (u.passwordHash == null || !u.passwordHash.matches(HASH))
          throw new IllegalArgumentException("passwordHash inválido para " + u.user);
        if (users.put(u.user, new Found(g.name, u)) != null)
          throw new IllegalArgumentException("Usuario repetido: " + u.user);
      }
    }
    var ids = new HashSet<String>();
    for (String id : Optional.ofNullable(d.blockedDevices).orElse(List.of())) {
      if (id == null || !id.matches("[0-9a-f]{64}"))
        throw new IllegalArgumentException("blockedDevices: usa la huella completa");
      ids.add(id);
    }
    blocked = Set.copyOf(ids);
  }

  static Config parse(byte[] json) throws IOException {
    return new Config(Server.JSON.readValue(json, Data.class));
  }

  int userCount() {
    return users.size();
  }

  /** Comprueba la contraseña en tiempo constante, también si el usuario no existe. */
  Optional<Found> login(String user, char[] password) throws Exception {
    Found f = user == null ? null : users.get(user);
    String h = f != null ? f.user.passwordHash : DUMMY;
    var spec =
        new PBEKeySpec(password, HexFormat.of().parseHex(h.substring(0, 32)), 600000, 256);
    try {
      byte[] candidate =
          SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
      boolean ok =
          MessageDigest.isEqual(HexFormat.of().parseHex(h.substring(33)), candidate) && f != null;
      return ok ? Optional.of(f) : Optional.empty();
    } finally {
      spec.clearPassword();
    }
  }

  private String mac(String id, String group, User u) {
    try {
      var m = Mac.getInstance("HmacSHA256");
      m.init(new SecretKeySpec(secret, "HmacSHA256"));
      byte[] out =
          m.doFinal(
              ("team-sync-token-v1|" + id + "|" + group + "|" + u.user + "|" + u.epoch)
                  .getBytes(StandardCharsets.UTF_8));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  String issue(String id, Found f) {
    return PREFIX + id + "." + mac(id, f.group, f.user) + "." + f.user.user;
  }

  Optional<Member> member(String token) {
    if (token == null || !token.startsWith(PREFIX)) return Optional.empty();
    String[] p = token.split("\\.", 4);
    if (p.length != 4 || !p[1].matches("[0-9a-f]{64}")) return Optional.empty();
    Found f = users.get(p[3]);
    if (f == null || blocked.contains(p[1])) return Optional.empty();
    boolean ok =
        MessageDigest.isEqual(
            mac(p[1], f.group, f.user).getBytes(StandardCharsets.UTF_8),
            p[2].getBytes(StandardCharsets.UTF_8));
    return ok ? Optional.of(new Member(p[1], f.user.user, f.group, f.user.epoch)) : Optional.empty();
  }

  /** El usuario sigue en el archivo, con la misma época, y el equipo no está bloqueado. */
  boolean valid(Member m) {
    Found f = users.get(m.user);
    return f != null
        && f.group.equals(m.group)
        && f.user.epoch == m.epoch
        && !blocked.contains(m.id);
  }

  // --- Archivo activo, releído sin reiniciar -------------------------------------------------

  private static volatile Config live;
  private static byte[] liveBytes, badBytes;
  private static long checked;

  static boolean enabled() {
    return FILE != null;
  }

  static Config live() {
    if (live == null || System.currentTimeMillis() - checked > 3000) refresh();
    return live;
  }

  private static synchronized void refresh() {
    if (live != null && System.currentTimeMillis() - checked <= 3000) return;
    checked = System.currentTimeMillis();
    try {
      byte[] bytes = Files.readAllBytes(FILE);
      if (liveBytes != null && Arrays.equals(bytes, liveBytes)) return;
      try {
        live = parse(bytes);
        liveBytes = bytes;
        badBytes = null;
        if (checked > 0) System.out.println("Configuración cargada: " + live.userCount() + " usuarios");
      } catch (Exception e) {
        if (live == null) throw new IllegalStateException("Configuración inválida: " + e.getMessage());
        if (!Arrays.equals(bytes, badBytes))
          System.err.println("Configuración inválida, se conserva la anterior: " + e.getMessage());
        badBytes = bytes;
      }
    } catch (IOException e) {
      if (live == null)
        throw new IllegalStateException("No se pudo leer SYNC_CONFIG (" + FILE + ")", e);
    }
  }
}
