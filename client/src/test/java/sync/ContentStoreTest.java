package sync;

import static org.junit.jupiter.api.Assertions.*;
import static sync.ContentStore.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ContentStoreTest {
  @TempDir Path home;

  private static byte[] bytes(int size) {
    byte[] data = new byte[size];
    new Random(81).nextBytes(data);
    return data;
  }

  private static Block block(byte[] data, int offset) {
    byte[] chunk = Arrays.copyOfRange(data, offset, Math.min(offset + BLOCK, data.length));
    return new Block(data.length, offset, chunk, Client.hash(chunk));
  }

  @Test
  void missingChecksumAfterCheckpointRequiresRetransmission() throws Exception {
    var store = new ContentStore(home, 8 * MIB);
    byte[] data = bytes(17 * BLOCK + 7);
    String key = Client.hash(data);
    var download = store.new Download(key);
    for (int i = 0; i < 17; i++) assertFalse(download.accept(block(data, i * BLOCK)));
    try (var sums = java.nio.channels.FileChannel.open(
        home.resolve("partial/" + key + ".sha256"), StandardOpenOption.WRITE)) {
      sums.truncate(16 * 32 + 7);
    }
    var resumed = store.new Download(key);
    assertEquals(16 * BLOCK, resumed.offset());
    assertFalse(resumed.accept(block(data, 16 * BLOCK)));
    assertTrue(resumed.accept(block(data, 17 * BLOCK)));
    assertEquals(key, digest(store.object(key)));
  }

  @Test
  void configurableBounds() {
    assertEquals(100L * 1024 * 1024, parseLimit("100"));
    assertEquals(4096L * 1024 * 1024, parseLimit("4096"));
    for (String invalid : new String[] {"0", "-3", "4097", "1.5", "abc", "999999999999999999999"})
      assertThrows(IllegalArgumentException.class, () -> parseLimit(invalid));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, BLOCK - 1, BLOCK, BLOCK + 1, 4 * BLOCK})
  void exactAndShortFinalBlock(int size) throws Exception {
    var source = new ContentStore(home.resolve("source"), MIB);
    var target = new ContentStore(home.resolve("target"), MIB);
    var f = home.resolve("example");
    Files.write(f, bytes(size));
    String hash = digest(f);
    source.snapshot(f, hash);
    var download = target.new Download(hash);
    do {
      assertFalse(target.contains(hash));
    } while (!download.accept(source.read(hash, download.offset())));
    assertEquals(-1, Files.mismatch(f, target.object(hash)));
  }

  @Test
  void rejectsCorruptionOutOfOrderAndOversize() throws Exception {
    var store = new ContentStore(home, MIB);
    var data = bytes(BLOCK + 20);
    String key = Client.hash(data);
    var download = store.new Download(key);
    assertThrows(IOException.class, () -> download.accept(block(data, BLOCK)));
    var first = block(data, 0);
    assertThrows(
        IOException.class,
        () -> download.accept(new Block(MIB + 1, 0, first.data(), first.checksum())));
    first.data()[20]++;
    assertThrows(IOException.class, () -> download.accept(first));
    assertEquals(0, download.offset());
    assertFalse(download.accept(block(data, 0)));
    assertThrows(IOException.class, () -> download.accept(block(data, 0)));
    assertThrows(
        IOException.class,
        () -> download.accept(new Block(BLOCK, BLOCK, new byte[0], Client.hash(new byte[0]))));
    assertFalse(store.contains(key));
  }

  @Test
  void truncatedTailAfterProcessCrashIsNotTrusted() throws Exception {
    var store = new ContentStore(home, MIB);
    var data = bytes(BLOCK + 117);
    String key = Client.hash(data);
    assertFalse(store.new Download(key).accept(block(data, 0)));
    Files.write(home.resolve("partial/" + key + ".part"), bytes(100), StandardOpenOption.APPEND);
    var second = new ContentStore(home, MIB);
    var resumed = second.new Download(key);
    assertEquals(BLOCK, resumed.offset());
    assertTrue(resumed.accept(block(data, BLOCK)));
    assertEquals(key, digest(second.object(key)));
  }

  @Test
  void damagedPrefixIsTrimmedAtFirstBadBlock() throws Exception {
    var store = new ContentStore(home, MIB);
    var data = bytes(2 * BLOCK + 1);
    String key = Client.hash(data);
    var download = store.new Download(key);
    download.accept(block(data, 0));
    download.accept(block(data, BLOCK));
    var saved = home.resolve("partial/" + key + ".part");
    byte[] partial = Files.readAllBytes(saved);
    partial[BLOCK + 5] ^= 1;
    Files.write(saved, partial);
    var resumed = store.new Download(key);
    assertEquals(BLOCK, resumed.offset());
    assertFalse(resumed.accept(block(data, BLOCK)));
    assertTrue(resumed.accept(block(data, 2 * BLOCK)));
    assertEquals(key, digest(store.object(key)));
  }

  @Test
  void badFinalHashNeverReplacesDestination() throws Exception {
    var store = new ContentStore(home, MIB);
    var key = Client.hash(bytes(20));
    var receiver = store.new Download(key);
    assertThrows(IOException.class, () -> receiver.accept(block(bytes(21), 0)));
    assertFalse(store.contains(key));
    assertEquals(0, store.new Download(key).offset());
    var from = Files.write(home.resolve("from"), bytes(21));
    var to = Files.writeString(home.resolve("to"), "original");
    assertThrows(IOException.class, () -> store.publish(from, to, key));
    assertEquals("original", Files.readString(to));
  }

  @Test
  void refusesPathsInsteadOfHashes() throws Exception {
    var store = new ContentStore(home, MIB);
    assertThrows(IllegalArgumentException.class, () -> store.new Download("../other"));
  }
}
