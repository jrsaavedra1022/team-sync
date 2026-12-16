package sync;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RetentionTest {
  @TempDir Path home;
  final Instant now = Instant.now();
  final Retention policy = new Retention(72, 24, 60);

  Path file(String path, int hours) throws Exception {
    Path f = home.resolve(path);
    Files.createDirectories(f.getParent());
    Files.write(f, new byte[13]);
    Files.setLastModifiedTime(f, FileTime.from(now.minus(Duration.ofHours(hours))));
    return f;
  }

  @Test
  void onlyUnreferencedOldObjects() throws Exception {
    String key = "a".repeat(64);
    var keep = file("objects/" + key, 100);
    var old = file("objects/" + "b".repeat(64), 25);
    var recent = file("objects/" + "c".repeat(64), 10);
    var other = file("objects/custom", 100);
    var conflict = file("conflicts/" + key, 500);
    assertEquals(13, policy.clean(home, Set.of(key), now));
    assertFalse(Files.exists(old));
    for (var f : List.of(keep, recent, other, conflict)) assertTrue(Files.exists(f));
  }

  @Test
  void keepActiveAndFreshPairs() throws Exception {
    String key = "d".repeat(64), active = "e".repeat(64);
    var part = file("partial/" + key + ".part", 80);
    var ledger = file("partial/" + key + ".sha256", 1);
    var live = file("partial/" + active + ".part", 90);
    assertEquals(0, policy.clean(home, Set.of(active), now));
    assertEquals(26, policy.clean(home, Set.of(active), now.plus(Duration.ofDays(4))));
    assertTrue(Files.exists(live));
    assertFalse(Files.exists(part));
    assertFalse(Files.exists(ledger));
  }

  @Test
  void journalAndDisabledCleanup() throws Exception {
    file("objects/" + "a".repeat(64), 300);
    file("partial/" + "b".repeat(64) + ".sha256", 300);
    assertEquals(0, new Retention(0, 0, 1).clean(home, Set.of(), now));
    file("pending.json", 0);
    assertEquals(0, policy.clean(home, Set.of(), now));
    assertThrows(IllegalArgumentException.class, () -> new Retention(-1, 24, 60));
    assertThrows(IllegalArgumentException.class, () -> new Retention(72, 24, 0));
  }

  @Test
  void doNotTraverseLinks() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeFalse(
        System.getProperty("os.name").startsWith("Windows"));
    var f = file("other/" + "a".repeat(64), 400);
    Files.createSymbolicLink(home.resolve("objects"), f.getParent());
    assertEquals(0, policy.clean(home, Set.of(), now));
    assertTrue(Files.exists(f));
  }
}
