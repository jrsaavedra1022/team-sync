package sync;

import static java.nio.file.StandardCopyOption.*;
import static java.nio.file.StandardOpenOption.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.*;
import java.util.HexFormat;

/** Immutable objects addressed by SHA-256. A partial object is never a published file. */
final class ContentStore {
  static final int BLOCK = 256 * 1024;
  static final int MAX_FRAME = 320 * 1024;
  static final long MIB = 1024L * 1024;
  private static final long RESERVE = 128 * MIB;
  private final Path objects;
  private final Path partials;
  final long limit;

  ContentStore(Path home, long limit) throws IOException {
    this.limit = limit;
    objects = Files.createDirectories(home.resolve("objects"));
    partials = Files.createDirectories(home.resolve("partial"));
  }

  static long parseLimit(String value) {
    try {
      long n = Long.parseLong(value);
      if (n >= 1 && n <= 4096) return n * MIB;
    } catch (NumberFormatException ignored) {
    }
    throw new IllegalArgumentException("SYNC_MAX_FILE_MIB must be an integer from 1 to 4096");
  }

  private static volatile long lastSpace;

  static void space(Path folder, long required) throws IOException {
    long now = System.currentTimeMillis();
    // Para archivos pequeños basta con mirar el espacio libre una vez por segundo.
    if (required < 4 * MIB && now - lastSpace < 1000 && now >= lastSpace) return;
    lastSpace = now;
    if (Files.getFileStore(folder).getUsableSpace() < RESERVE + required)
      throw new FileSystemException(
          folder.toString(), null, "Not enough disk space. 128 MiB are kept free.");
  }

  static MessageDigest sha() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  static String digest(Path file) throws IOException {
    return stream(file, OutputStream.nullOutputStream(), Long.MAX_VALUE);
  }

  private static String stream(Path from, OutputStream to, long bound) throws IOException {
    var md = sha();
    byte[] buffer = new byte[BLOCK];
    long read = 0;
    try (var input = Files.newInputStream(from, LinkOption.NOFOLLOW_LINKS)) {
      for (int n; (n = input.read(buffer)) != -1; ) {
        read += n;
        if (read > bound) throw new IOException("The file grew while being read");
        md.update(buffer, 0, n);
        to.write(buffer, 0, n);
      }
    }
    return HexFormat.of().formatHex(md.digest());
  }

  Path object(String key) {
    if (key == null || !key.matches("[0-9a-f]{64}"))
      throw new IllegalArgumentException("Invalid SHA-256");
    return objects.resolve(key);
  }

  boolean contains(String key) {
    return Files.isRegularFile(object(key), LinkOption.NOFOLLOW_LINKS);
  }

  void publish(Path source, Path dest, String expected) throws IOException {
    publish(source, dest, expected, () -> {});
  }

  @FunctionalInterface
  interface BeforePublish {
    void validate() throws IOException;
  }

  void publish(Path source, Path dest, String expected, BeforePublish guard) throws IOException {
    publish(source, dest, expected, guard, true);
  }

  /**
   * Con {@code durable} falso no se espera al disco. Solo para objetos pequeños: su contenido se
   * comprueba al usarlo, y uno dañado por un corte de luz se descarta y se vuelve a pedir.
   */
  void publish(Path source, Path dest, String expected, BeforePublish guard, boolean durable)
      throws IOException {
    if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) > limit)
      throw new IOException("Object missing or above the configured limit");
    Path parent = Files.createDirectories(dest.getParent());
    space(parent, Files.size(source));
    Path tmp = Files.createTempFile(parent, ".sync-tmp-", ".part");
    try {
      String actual;
      try (var channel = FileChannel.open(tmp, WRITE)) {
        actual = stream(source, java.nio.channels.Channels.newOutputStream(channel), limit);
        if (durable) channel.force(true);
      }
      if (!expected.equals(actual)) {
        // Si lo dañado es un objeto guardado, se descarta para que se vuelva a descargar.
        if (source.startsWith(objects)) Files.deleteIfExists(source);
        throw new IOException("The fingerprint changed during the copy");
      }
      guard.validate();
      Files.move(tmp, dest, ATOMIC_MOVE, REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  void snapshot(Path source, String digest) throws IOException {
    if (!contains(digest))
      publish(source, object(digest), digest, () -> {}, Files.size(source) >= BLOCK);
  }

  /** Quita un objeto dañado para que se vuelva a pedir. */
  void discard(String key) throws IOException {
    Files.deleteIfExists(object(key));
  }

  boolean partialAboveLimit(String key) throws IOException {
    object(key);
    var path = partials.resolve(key + ".part");
    return Files.exists(path) && Files.size(path) > limit;
  }

  record Block(long size, long offset, byte[] data, String checksum) {}

  Block read(String key, long offset) throws IOException {
    Path source = object(key);
    try (var in = FileChannel.open(source, READ, LinkOption.NOFOLLOW_LINKS)) {
      long size = in.size();
      if (size > limit || offset < 0 || offset % BLOCK != 0 || offset > size) return null;
      byte[] data = new byte[(int) Math.min(size - offset, BLOCK)];
      in.position(offset);
      readFully(in, ByteBuffer.wrap(data));
      return new Block(size, offset, data, Client.hash(data));
    }
  }

  private static void readFully(FileChannel channel, ByteBuffer b) throws IOException {
    while (b.hasRemaining()) if (channel.read(b) < 0) throw new EOFException();
  }

  private static void append(Path file, byte[] data, boolean checkpoint) throws IOException {
    try (var out = FileChannel.open(file, CREATE, APPEND, LinkOption.NOFOLLOW_LINKS)) {
      var b = ByteBuffer.wrap(data);
      while (b.hasRemaining()) out.write(b);
      if (checkpoint) out.force(false);
    }
  }

  /**
   * Recheck the contiguous prefix on resume. A power failure may lose the unflushed tail.
   * A network disconnect alone does not discard blocks between checkpoints.
   */
  final class Download {
    private final Path target, part, ledger;
    private final String key;
    private long offset;
    private long total = -1;

    Download(String key) throws IOException {
      this.key = key;
      target = object(key);
      part = partials.resolve(key + ".part");
      ledger = partials.resolve(key + ".sha256");
      recover();
    }

    long offset() {
      return offset;
    }

    long total() {
      return total;
    }

    private void recover() throws IOException {
      if (!Files.exists(part) && !Files.exists(ledger)) return;
      try (var file = FileChannel.open(part, CREATE, READ, WRITE, LinkOption.NOFOLLOW_LINKS);
          var sums = FileChannel.open(ledger, CREATE, READ, WRITE, LinkOption.NOFOLLOW_LINKS)) {
        if (file.size() > limit) throw new IOException("Partial download is above the local limit");
        byte[] bytes = new byte[BLOCK], sum = new byte[32];
        var md = sha();
        while (offset + BLOCK <= file.size() && sums.position() + 32 <= sums.size()) {
          readFully(file, ByteBuffer.wrap(bytes));
          readFully(sums, ByteBuffer.wrap(sum));
          if (!MessageDigest.isEqual(md.digest(bytes), sum)) break;
          offset += BLOCK;
        }
        file.truncate(offset);
        sums.truncate(offset / BLOCK * 32);
      }
    }

    boolean accept(Block block) throws IOException {
      if (block.size < 0
          || block.size > limit
          || block.offset != offset
          || offset > block.size
          || (total != -1 && total != block.size)
          || block.data.length != Math.min(BLOCK, block.size - offset)
          || !Client.hash(block.data).equals(block.checksum))
        throw new IOException("Invalid or out-of-order block");
      total = block.size;
      space(partials, block.data.length);
      if (offset == 0 && block.data.length == block.size) {
        // Un solo bloque: no hay nada que reanudar. Se comprueba aquí y no se espera al disco.
        if (!key.equals(block.checksum)) throw new IOException("Final SHA-256 mismatch. Download discarded.");
        try (var out = FileChannel.open(part, CREATE, TRUNCATE_EXISTING, WRITE, LinkOption.NOFOLLOW_LINKS)) {
          var b = ByteBuffer.wrap(block.data);
          while (b.hasRemaining()) out.write(b);
        }
        Files.move(part, target, ATOMIC_MOVE, REPLACE_EXISTING);
        Files.deleteIfExists(ledger);
        offset = block.size;
        return true;
      }
      long end = offset + block.data.length;
      boolean checkpoint = end == total || end % (16L * BLOCK) == 0;
      append(part, block.data, checkpoint);
      if (block.data.length == BLOCK)
        append(ledger, HexFormat.of().parseHex(block.checksum), checkpoint);
      offset += block.data.length;
      if (offset < total) return false;
      if (!key.equals(digest(part))) {
        Files.deleteIfExists(ledger);
        Files.deleteIfExists(part);
        throw new IOException("Final SHA-256 mismatch. Download discarded.");
      }
      Files.move(part, target, ATOMIC_MOVE, REPLACE_EXISTING);
      Files.deleteIfExists(ledger);
      return true;
    }
  }
}
