package sync;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProgressTest {
  @Test
  void estimatesOnlyWhileMoving() {
    var meter = new TransferMeter();
    meter.sample(0, 0, 3001);
    assertEquals(-1, meter.eta);
    meter.sample(500_000_000L, 500, 2501);
    assertEquals(1000, meter.rate);
    assertEquals(3, meter.eta);
    meter.sample(1_000_000_000L, 1500, -1);
    assertEquals(1300, meter.rate);
    assertEquals(-1, meter.eta);
    meter.sample(4_000_000_000L, 1500, 100);
    assertEquals(0, meter.rate);
    assertEquals(-1, meter.eta);
    assertTrue(Popup.transferLabel(0, 1, .5, 1000, 3).endsWith("~3s left"));
    assertFalse(Popup.transferLabel(1, 1, 1, 1000, 3).contains("left"));
  }

  @Test
  void adaptsWithinGlobalBudget() {
    var w = new TransferMeter.Window();
    w.requested(0);
    w.received(100);
    for (int i = 1; i <= 80; i++) w.received(100 + i);
    assertEquals(24, w.blocks(1));
    assertEquals(2, w.blocks(16));
    for (int i = 1; i <= 80; i++) w.received(180 + 100L * i);
    assertEquals(8, w.blocks(1));
  }

  @Test
  void largeFileAndRetry() {
    var p = new Agent.UploadProgress();
    var a = new Agent.Request("a", "big", "hash");
    var b = new Agent.Request("b", "big", "hash");
    p.sent(a, 25, 100, 0);
    assertEquals(.25, p.fraction());
    p.sent(a, 75, 100, 1);
    p.sent(a, 25, 100, 2);
    assertEquals(.75, p.fraction());
    p.sent(b, 10, 100, 3);
    assertEquals(2, p.total());
    assertEquals(115, p.remaining());
    assertEquals(.75, p.fraction());
    p.sent(a, 100, 100, 4);
    assertTrue(p.fraction() < 1);
    p.sent(b, 100, 100, 5);
    assertEquals(1, p.fraction());
    p.sent(a, 50, 100, 6);
    assertEquals(.5, p.fraction());
    p.expire(4000);
    assertEquals(0, p.total());
    p.sent(b, 0, 0, 5000);
    assertEquals(1, p.fraction());
  }

  @Test
  void showSlowTransfersAndAvoidPrematureCompletion() {
    assertEquals(99, Popup.percent(.9999, true));
    assertEquals(100, Popup.percent(1, false));
    assertTrue(new Popup.Flow(0, 0, 0, 0, 10, 0, 1, .1, -1, 9).sending());
    assertFalse(new Popup.Flow(0, 0, 0, 5000, 5000, 0, 0, 0, -1, -1).active());
  }

  @Test
  void lockedStatusIsRetriedEvenWhenCountersHaveNotChanged(@TempDir Path dir) throws Exception {
    Path target = Files.createDirectory(dir.resolve("status.json"));
    Path blocker = Files.createFile(target.resolve("block"));
    var file = new Agent.StatusFile(target);
    Map<String, Object> report = Map.of("files", 3);
    file.publish(report);
    assertTrue(Files.exists(blocker));
    Files.delete(blocker);
    Files.delete(target);
    file.publish(report);
    assertEquals(3, Client.JSON.readTree(Files.readAllBytes(target)).get("files").asInt());
  }
}
