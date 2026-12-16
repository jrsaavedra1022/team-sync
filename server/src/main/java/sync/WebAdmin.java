package sync;

import static sync.Server.*;

import java.security.MessageDigest;
import java.util.*;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/** Independent, short-lived sessions. The permanent CLI token never reaches the browser. */
@RestController
final class WebAdmin {
  private final String user;
  private final Map<String, Long> sessions = new HashMap<>();
  private final Deque<Long> failures = new ArrayDeque<>();
  private final byte[] salt, expected;

  WebAdmin() {
    // El archivo de configuración tiene prioridad sobre las variables de entorno.
    var fromFile = Config.enabled() ? Config.live().admin : null;
    user = fromFile != null ? fromFile.user() : System.getenv("SYNC_WEB_USER");
    String config = fromFile != null ? fromFile.passwordHash() : System.getenv("SYNC_WEB_PASSWORD_HASH");
    if (config == null && user == null) {
      salt = expected = null;
      return;
    }
    if (user == null
        || user.isBlank()
        || config == null
        || !config.matches("[0-9a-f]{32}:[0-9a-f]{64}"))
      throw new IllegalArgumentException("Configura SYNC_WEB_USER y SYNC_WEB_PASSWORD_HASH");
    salt = HexFormat.of().parseHex(config.substring(0, 32));
    expected = HexFormat.of().parseHex(config.substring(33));
  }

  record Credentials(String username, char[] password) {}

  @PostMapping(path = "/v1/session", consumes = "application/json")
  synchronized Map<String, String> login(@RequestBody Credentials input) throws Exception {
    check(expected != null, HttpStatus.NOT_FOUND);
    long now = System.currentTimeMillis();
    failures.removeIf(t -> t <= now - 60000);
    check(failures.size() < 8, HttpStatus.TOO_MANY_REQUESTS);
    check(input.password != null && input.password.length <= 256, HttpStatus.BAD_REQUEST);
    var spec = new PBEKeySpec(input.password, salt, 600000, 256);
    Arrays.fill(input.password, '\0');
    try {
      byte[] candidate =
          SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
      if (!MessageDigest.isEqual(expected, candidate) || !user.equals(input.username)) {
        failures.add(now);
        throw new org.springframework.web.server.ResponseStatusException(HttpStatus.UNAUTHORIZED);
      }
    } finally {
      spec.clearPassword();
    }
    sessions.values().removeIf(t -> t <= now);
    check(sessions.size() < 32, HttpStatus.TOO_MANY_REQUESTS);
    String token = random();
    sessions.put(hash(token), now + 1800000);
    return Map.of("token", token);
  }

  synchronized boolean valid(String token) {
    return sessions.getOrDefault(hash(token), 0L) > System.currentTimeMillis();
  }

  @DeleteMapping("/v1/session")
  synchronized void logout(@RequestHeader("Authorization") String h) {
    sessions.remove(hash(auth(h)));
  }
}
