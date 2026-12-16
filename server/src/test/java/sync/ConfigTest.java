package sync;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ConfigTest {
  static final String SECRET = "s".repeat(40);
  static final String ID = "ab".repeat(32);
  static String anaHash;

  static String hash(String password) throws Exception {
    byte[] salt = new byte[16];
    new java.security.SecureRandom().nextBytes(salt);
    byte[] out =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(new PBEKeySpec(password.toCharArray(), salt, 600000, 256))
            .getEncoded();
    return HexFormat.of().formatHex(salt) + ":" + HexFormat.of().formatHex(out);
  }

  @BeforeAll
  static void hashes() throws Exception {
    anaHash = hash("clave-de-ana-123");
  }

  static Config config(String secret, String users, String extra) throws Exception {
    return Config.parse(
        ("{\"secret\":\"%s\",\"groups\":[{\"name\":\"Proyecto\",\"users\":[%s]}]%s}"
                .formatted(secret, users, extra))
            .getBytes(StandardCharsets.UTF_8));
  }

  static String ana(long epoch) {
    return "{\"user\":\"ana\",\"passwordHash\":\"%s\",\"epoch\":%d}".formatted(anaHash, epoch);
  }

  @Test
  void passwordIsCheckedAndUnknownUsersFail() throws Exception {
    var cfg = config(SECRET, ana(0), "");
    assertEquals("Proyecto", cfg.login("ana", "clave-de-ana-123".toCharArray()).orElseThrow().group());
    assertTrue(cfg.login("ana", "otra".toCharArray()).isEmpty());
    assertTrue(cfg.login("nadie", "clave-de-ana-123".toCharArray()).isEmpty());
    assertTrue(cfg.login(null, "x".toCharArray()).isEmpty());
  }

  @Test
  void tokenRoundTripSurvivesAServerRestart() throws Exception {
    var first = config(SECRET, ana(0), "");
    String token = first.issue(ID, first.login("ana", "clave-de-ana-123".toCharArray()).get());
    // Otro proceso con el mismo archivo valida el mismo token: no hay estado en disco.
    var restarted = config(SECRET, ana(0), "");
    var member = restarted.member(token).orElseThrow();
    assertEquals(ID, member.id());
    assertEquals("ana", member.user());
    assertEquals("Proyecto", member.group());
    assertTrue(restarted.valid(member));
  }

  @Test
  void tamperedOrForeignTokensAreRejected() throws Exception {
    var cfg = config(SECRET, ana(0), "");
    String token = cfg.issue(ID, cfg.login("ana", "clave-de-ana-123".toCharArray()).get());
    assertTrue(cfg.member(token.replace(ID, "cd".repeat(32))).isEmpty());
    assertTrue(cfg.member(token.substring(0, token.length() - 4) + "xxxx").isEmpty());
    assertTrue(cfg.member(token.replace(".ana", ".luis")).isEmpty());
    assertTrue(cfg.member("st1.basura").isEmpty());
    assertTrue(cfg.member(null).isEmpty());
    assertTrue(cfg.member("x".repeat(32)).isEmpty());
  }

  @Test
  void removingTheUserRevokesTheToken() throws Exception {
    var cfg = config(SECRET, ana(0), "");
    String token = cfg.issue(ID, cfg.login("ana", "clave-de-ana-123".toCharArray()).get());
    var member = cfg.member(token).orElseThrow();
    var without = config(SECRET, "", "");
    assertTrue(without.member(token).isEmpty());
    assertFalse(without.valid(member));
  }

  @Test
  void epochBumpBlockedIdAndSecretRotationRevokeTokens() throws Exception {
    var cfg = config(SECRET, ana(0), "");
    String token = cfg.issue(ID, cfg.login("ana", "clave-de-ana-123".toCharArray()).get());
    var member = cfg.member(token).orElseThrow();
    var bumped = config(SECRET, ana(1), "");
    assertTrue(bumped.member(token).isEmpty());
    assertFalse(bumped.valid(member));
    var blocked = config(SECRET, ana(0), ",\"blockedDevices\":[\"" + ID + "\"]");
    assertTrue(blocked.member(token).isEmpty());
    assertFalse(blocked.valid(member));
    var rotated = config("t".repeat(40), ana(0), "");
    assertTrue(rotated.member(token).isEmpty());
  }

  @Test
  void invalidConfigurationIsRejected() throws Exception {
    assertThrows(IllegalArgumentException.class, () -> config("corto", ana(0), ""));
    assertThrows(IllegalArgumentException.class, () -> config(SECRET, ana(0) + "," + ana(0), ""));
    assertThrows(
        IllegalArgumentException.class,
        () -> config(SECRET, "{\"user\":\"Ana Lopez\",\"passwordHash\":\"" + anaHash + "\"}", ""));
    assertThrows(
        IllegalArgumentException.class,
        () -> config(SECRET, "{\"user\":\"ana\",\"passwordHash\":\"mal\"}", ""));
    assertThrows(
        IllegalArgumentException.class, () -> config(SECRET, ana(0), ",\"maxDevicesPerUser\":0"));
    assertThrows(
        IllegalArgumentException.class, () -> config(SECRET, ana(0), ",\"blockedDevices\":[\"x\"]"));
  }

  @Test
  void defaultsAllowThreeDevices() throws Exception {
    assertEquals(3, config(SECRET, ana(0), "").maxDevices);
    assertEquals(5, config(SECRET, ana(0), ",\"maxDevicesPerUser\":5").maxDevices);
  }
}
