package sync;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/** Runs exclusively on the agent thread, between messages, under the profile lock. */
record Retention(int partialHours, int cacheHours, int intervalMinutes) {
  static final Pattern OBJECT = Pattern.compile("[a-f0-9]{64}");
  static final Pattern PART = Pattern.compile("([a-f0-9]{64})\\.(part|sha256)");

  Retention {
    if (partialHours < 0
        || cacheHours < 0
        || partialHours > 87600
        || cacheHours > 87600
        || intervalMinutes < 1
        || intervalMinutes > 1440)
      throw new IllegalArgumentException("Revisa las horas de conservación y el intervalo.");
  }

  static Retention load(Path file) throws IOException {
    if (Files.exists(file)) return Client.JSON.readValue(Files.readAllBytes(file), Retention.class);
    return new Retention(
        Integer.parseInt(System.getenv().getOrDefault("SYNC_PARTIAL_HOURS", "72")),
        Integer.parseInt(System.getenv().getOrDefault("SYNC_CACHE_HOURS", "24")),
        Integer.parseInt(System.getenv().getOrDefault("SYNC_CLEANUP_MINUTES", "60")));
  }

  long clean(Path home, Set<String> keep, Instant now) throws IOException {
    if (Files.exists(home.resolve("pending.json"), NOFOLLOW_LINKS)) return 0;
    long bytes = 0;
    Path objects = home.resolve("objects"), partial = home.resolve("partial");
    if (cacheHours > 0 && Files.isDirectory(objects, NOFOLLOW_LINKS)) {
      try (var files = Files.newDirectoryStream(objects)) {
        for (Path file : files) {
          String key = file.getFileName().toString();
          if (!keep.contains(key)
              && OBJECT.matcher(key).matches()
              && expired(file, cacheHours, now)) bytes += remove(file);
        }
      }
    }
    if (partialHours > 0 && Files.isDirectory(partial, NOFOLLOW_LINKS)) {
      try (var files = Files.newDirectoryStream(partial)) {
        for (Path file : files) {
          var match = PART.matcher(file.getFileName().toString());
          if (!match.matches() || keep.contains(match.group(1))) continue;
          Path part = partial.resolve(match.group(1) + ".part"),
              ledger = partial.resolve(match.group(1) + ".sha256");
          if (expired(part, partialHours, now) && expired(ledger, partialHours, now)) {
            bytes += remove(part);
            bytes += remove(ledger);
          }
        }
      }
    }
    return bytes;
  }

  private static boolean expired(Path file, int hours, Instant now) throws IOException {
    return Files.notExists(file, NOFOLLOW_LINKS)
        || Files.isRegularFile(file, NOFOLLOW_LINKS)
            && Files.getLastModifiedTime(file, NOFOLLOW_LINKS)
                .toInstant()
                .isBefore(now.minus(Duration.ofHours(hours)));
  }

  private static long remove(Path f) throws IOException {
    if (!Files.isRegularFile(f, NOFOLLOW_LINKS)) return 0;
    long size = Files.size(f);
    return Files.deleteIfExists(f) ? size : 0;
  }
}
