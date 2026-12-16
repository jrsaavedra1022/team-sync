package sync;

import java.awt.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.net.URI;
import javax.swing.Timer;

/**
 * Icono en la bandeja del sistema, junto al reloj. Muestra el estado con un color, gira mientras
 * transfiere y permite abrir el panel, pausar, reanudar y sincronizar ahora.
 */
final class Tray implements AutoCloseable {
  enum Mood {
    OK(new Color(0x2E9E5B)),
    BUSY(new Color(0x2F7DE1)),
    WAIT(new Color(0xE0A100)),
    OFF(new Color(0x7A7F87)),
    BAD(new Color(0xD64545));

    final Color color;

    Mood(Color color) {
      this.color = color;
    }
  }

  private final SystemTray tray = SystemTray.getSystemTray();
  private final TrayIcon icon;
  private final String panel;
  private final MenuItem status = new MenuItem("Sin configurar");
  private final MenuItem toggle = new MenuItem("Pausar sincronización");
  private final MenuItem now = new MenuItem("Sincronizar ahora");
  private final Timer timer;
  private volatile Agent agent;
  private Mood shown;
  private int frame = -1;

  /** Devuelve null, con un aviso, si el sistema no tiene bandeja. */
  static Tray create(String panelUrl) {
    try {
      if (!GraphicsEnvironment.isHeadless() && SystemTray.isSupported())
        return new Tray(panelUrl);
      System.out.println("Sin bandeja del sistema disponible. Usa el panel local.");
      return null;
    } catch (AWTException | RuntimeException | Error e) {
      // Sin pantalla, AWT puede lanzar un AWTError en lugar de devolver false.
      System.out.println("No se pudo crear el icono de bandeja. Usa el panel local.");
      return null;
    }
  }

  private Tray(String panelUrl) throws AWTException {
    panel = panelUrl;
    var open = new MenuItem("Abrir panel");
    var quit = new MenuItem("Salir");
    status.setEnabled(false);
    toggle.setEnabled(false);
    now.setEnabled(false);
    open.addActionListener(e -> open());
    now.addActionListener(e -> syncNow());
    toggle.addActionListener(
        e -> {
          var a = agent;
          if (a != null) a.paused = !a.paused;
        });
    quit.addActionListener(
        e -> {
          close();
          System.exit(0);
        });
    var menu = new PopupMenu();
    menu.add(status);
    menu.addSeparator();
    menu.add(now);
    menu.add(toggle);
    menu.add(open);
    menu.addSeparator();
    menu.add(quit);
    icon = new TrayIcon(image(Mood.WAIT.color, 64, 0), "Team Sync", menu);
    icon.setImageAutoSize(true);
    // Doble clic en Windows, clic en otros sistemas: sincronizar ahora.
    icon.addActionListener(e -> syncNow());
    tray.add(icon);
    timer = new Timer(250, e -> refresh());
    timer.start();
  }

  void attach(Agent a) {
    agent = a;
  }

  private void syncNow() {
    var a = agent;
    if (a == null) open();
    else if (!a.paused) a.syncNow = true;
  }

  private void open() {
    try {
      if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
        Desktop.getDesktop().browse(URI.create(panel));
        return;
      }
    } catch (Exception ignored) {
    }
    System.out.println("Abre el panel local: " + panel);
  }

  static Mood mood(boolean attached, boolean paused, String state, int busy) {
    if (!attached) return Mood.WAIT;
    if (paused) return Mood.OFF;
    if (state.startsWith("Autorización")
        || state.startsWith("Detenido")
        || state.equals("Desconectado")) return Mood.BAD;
    if (state.startsWith("Pendiente") || state.startsWith("Esperando")) return Mood.WAIT;
    return busy > 0 ? Mood.BUSY : Mood.OK;
  }

  private void refresh() {
    var a = agent;
    String state = a == null ? "Sin configurar: abre el panel" : a.state;
    boolean paused = a != null && a.paused;
    Mood mood = mood(a != null, paused, state, a == null ? 0 : a.busy);
    if (mood == Mood.BUSY) frame = (frame + 1) % 12;
    else if (frame != 0 || shown != mood) frame = 0;
    var text = paused ? "Pausado" : state.isEmpty() ? "Conectando…" : state;
    status.setLabel(text);
    toggle.setLabel(paused ? "Reanudar sincronización" : "Pausar sincronización");
    toggle.setEnabled(a != null);
    now.setEnabled(a != null && !paused);
    icon.setToolTip("Team Sync · " + text);
    if (mood != Mood.BUSY && mood == shown) return;
    shown = mood;
    icon.setImage(image(mood.color, 64, Math.toRadians(frame * 30)));
  }

  /** Disco de color con dos flechas de sincronización, giradas {@code angle} radianes. */
  static BufferedImage image(Color color, int size, double angle) {
    var img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
    var g = img.createGraphics();
    try {
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
      g.setColor(color);
      g.fill(new Ellipse2D.Double(1, 1, size - 2, size - 2));
      g.rotate(angle, size / 2.0, size / 2.0);
      g.setColor(Color.WHITE);
      g.setStroke(new BasicStroke(size * 0.09f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
      double c = size / 2.0, r = size * 0.27, h = size * 0.15;
      for (int k = 0; k < 2; k++) {
        double start = k * 180 + 20;
        g.draw(new Arc2D.Double(c - r, c - r, 2 * r, 2 * r, start, 120, Arc2D.OPEN));
        double a = Math.toRadians(start + 120);
        double px = c + r * Math.cos(a), py = c - r * Math.sin(a);
        double tx = -Math.sin(a), ty = -Math.cos(a), nx = -ty, ny = tx;
        var head = new Path2D.Double();
        head.moveTo(px + tx * h, py + ty * h);
        head.lineTo(px + nx * h * 0.8, py + ny * h * 0.8);
        head.lineTo(px - nx * h * 0.8, py - ny * h * 0.8);
        head.closePath();
        g.fill(head);
      }
    } finally {
      g.dispose();
    }
    return img;
  }

  @Override
  public void close() {
    if (timer != null) timer.stop();
    tray.remove(icon);
  }
}
