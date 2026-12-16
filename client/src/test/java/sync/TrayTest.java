package sync;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.Color;
import org.junit.jupiter.api.Test;

class TrayTest {
  @Test
  void stateDecidesTheIcon() {
    assertEquals(Tray.Mood.WAIT, Tray.mood(false, false, "", 0));
    assertEquals(Tray.Mood.OFF, Tray.mood(true, true, "Connected to group", 3));
    assertEquals(Tray.Mood.BAD, Tray.mood(true, false, "Authorization denied", 0));
    assertEquals(Tray.Mood.BAD, Tray.mood(true, false, "Disconnected", 0));
    assertEquals(Tray.Mood.WAIT, Tray.mood(true, false, "Waiting for other devices", 0));
    assertEquals(Tray.Mood.BUSY, Tray.mood(true, false, "Connected to group", 2));
    assertEquals(Tray.Mood.OK, Tray.mood(true, false, "Connected to group", 0));
  }

  @Test
  void iconIsDrawnWithoutADisplay() {
    var img = Tray.image(Tray.Mood.OK.color, 64, 0);
    assertEquals(64, img.getWidth());
    assertEquals(0, img.getRGB(0, 0) >>> 24, "la esquina es transparente");
    assertEquals(0xFF, img.getRGB(32, 6) >>> 24, "el disco es opaco");
    // Girar el icono cambia los píxeles: la animación se nota.
    assertNotEquals(
        Tray.image(Color.BLUE, 64, 0).getRGB(46, 32), Tray.image(Color.BLUE, 64, Math.PI / 2).getRGB(46, 32));
  }
}
