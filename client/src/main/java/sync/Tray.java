package sync;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import javax.swing.JDialog;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/**
 * Icono en la bandeja del sistema, junto al reloj. Muestra el estado con un color y gira mientras
 * transfiere. Al pulsarlo abre la ventana para registrarse, conectar y desconectar.
 */
final class Tray implements AutoCloseable, Popup.Host {
  enum Mood {
    OK(Popup.BLUE),
    BUSY(Popup.BLUE),
    WAIT(new Color(0xE0A100)),
    OFF(new Color(0x7A7F87)),
    BAD(new Color(0xD64545));

    final Color color;

    Mood(Color color) {
      this.color = color;
    }
  }

  private final SystemTray tray = SystemTray.getSystemTray();
  /** Se completa al registrarse desde la ventana, o al arrancar si ya había perfil. */
  volatile CompletableFuture<Client.Profile> ready;

  /** Cambio de configuración pendiente. Devuelve el perfil a usar, o null si hay que registrarse. */
  private volatile Callable<Client.Profile> change;

  private final TrayIcon icon;
  private final JDialog window = new JDialog((Frame) null, "Team Sync");
  private final Popup popup;
  private final MenuItem status = new MenuItem("Not set up");
  private final MenuItem toggle = new MenuItem("Disconnect");
  private final MenuItem now = new MenuItem("Sync now");
  private final Timer timer;
  private volatile Agent agent;
  private long lastRx, lastTx, lastTick;
  private double down, up;
  private Agent measured;
  private Mood shown;
  private int frame = -1;

  /** Devuelve null, con un aviso, si el sistema no tiene bandeja. */
  static Tray create(CompletableFuture<Client.Profile> ready) {
    try {
      if (!GraphicsEnvironment.isHeadless() && SystemTray.isSupported()) return new Tray(ready);
      System.out.println("No system tray available. Use the local panel.");
      return null;
    } catch (AWTException | RuntimeException | Error e) {
      // Sin pantalla, AWT puede lanzar un AWTError en lugar de devolver false.
      System.out.println("Could not create the tray icon. Use the local panel.");
      return null;
    }
  }

  private Tray(CompletableFuture<Client.Profile> ready) throws AWTException {
    this.ready = ready;
    popup = new Popup(this, ready.getNow(null));
    popup.toggle.addActionListener(e -> connect());
    window.setUndecorated(true);
    // La ventana se queda hasta que se cierra con la X, con Esc o desde el menú del icono.
    window.setContentPane(popup);
    window.pack();
    var open = new MenuItem("Open");
    var quit = new MenuItem("Quit");
    status.setEnabled(false);
    toggle.setEnabled(false);
    now.setEnabled(false);
    open.addActionListener(e -> show());
    now.addActionListener(e -> syncNow());
    toggle.addActionListener(e -> connect());
    quit.addActionListener(e -> quit());
    var menu = new PopupMenu();
    menu.add(status);
    menu.addSeparator();
    menu.add(toggle);
    menu.add(now);
    menu.add(open);
    menu.addSeparator();
    menu.add(quit);
    icon = new TrayIcon(image(Mood.WAIT.color, 64, 0), "Team Sync", menu);
    icon.setImageAutoSize(true);
    icon.addMouseListener(
        new MouseAdapter() {
          @Override
          public void mouseClicked(MouseEvent e) {
            if (e.getButton() != MouseEvent.BUTTON1) return;
            // Si ya está abierta, solo se trae al frente: se cierra con la X.
            show();
          }
        });
    tray.add(icon);
    timer = new Timer(250, e -> refresh());
    timer.start();
    // Sin perfil, la ventana de acceso aparece al arrancar. Tras una actualización, también.
    boolean updated = false;
    try {
      updated = Files.deleteIfExists(Client.HOME.resolve("opened-after-update"));
    } catch (IOException ignored) {
    }
    if (!ready.isDone() || updated) SwingUtilities.invokeLater(this::show);
  }

  void attach(Agent a) {
    agent = a;
  }

  private void connect() {
    var a = agent;
    if (a != null) a.paused = !a.paused;
    refresh();
  }

  @Override
  public void enrolled(Client.Profile profile) {
    ready.complete(profile);
  }

  @Override
  public void save(Client.Profile updated) {
    apply(
        () -> {
          Client.save(Client.CONFIG, Client.JSON.writeValueAsBytes(updated));
          return updated;
        });
  }

  @Override
  public void unlink(Client.Profile profile) {
    apply(
        () -> {
          Client.unlink(profile);
          return null;
        });
  }

  private void apply(Callable<Client.Profile> next) {
    var a = agent;
    if (a == null) return;
    change = next;
    a.stopped = true;
  }

  /** Lo llama el hilo del agente cuando este ya se ha detenido. */
  void applyChange() {
    var previous = ready.getNow(null);
    Client.Profile next;
    try {
      next = change.call();
    } catch (Exception e) {
      System.err.println("Changes were not saved: " + e.getMessage());
      next = previous;
    }
    var future = new CompletableFuture<Client.Profile>();
    if (next != null) future.complete(next);
    agent = null;
    ready = future;
    var result = next;
    SwingUtilities.invokeLater(
        () -> {
          popup.changed(result, previous);
          if (result == null) show();
        });
  }

  @Override
  public void syncNow() {
    var a = agent;
    if (a != null && !a.paused) a.syncNow = true;
  }

  /** Muestra la ventana en la esquina del área útil, junto a la bandeja. */
  private void show() {
    if (window.isVisible()) {
      // Ya está abierta: no se pierde dónde se estaba, solo se trae al frente.
      window.toFront();
      window.requestFocus();
      return;
    }
    popup.home();
    window.pack();
    place();
    refresh();
    window.setVisible(true);
    window.toFront();
    window.requestFocus();
  }

  @Override
  public void resized() {
    if (!window.isVisible()) return;
    window.pack();
    place();
  }

  /** Ancla la ventana a la esquina, también cuando cambia de alto. */
  private void place() {
    var config = window.getGraphicsConfiguration();
    var bounds = config.getBounds();
    var insets = Toolkit.getDefaultToolkit().getScreenInsets(config);
    int x = bounds.x + bounds.width - insets.right - window.getWidth() - 8;
    // En macOS la barra de menú está arriba.
    int y =
        insets.top > insets.bottom
            ? bounds.y + insets.top + 8
            : bounds.y + bounds.height - insets.bottom - window.getHeight() - 8;
    window.setLocation(x, y);
  }

  @Override
  public void hide() {
    if (!window.isVisible()) return;
    window.setVisible(false);
  }

  @Override
  public void quit() {
    close();
    System.exit(0);
  }

  /** Velocidad suavizada y avance de la tanda actual. */
  private Popup.Flow flow(Agent a) {
    long now = System.nanoTime();
    if (a == null) {
      measured = null;
      down = up = 0;
      return Popup.Flow.NONE;
    }
    long rx = a.rxBytes, tx = a.txBytes;
    if (a != measured) {
      measured = a;
      lastRx = rx;
      lastTx = tx;
      lastTick = now;
      down = up = 0;
    }
    double seconds = (now - lastTick) / 1e9;
    if (seconds >= 0.2) {
      // Media móvil: la velocidad no salta a cada bloque.
      down += 0.3 * ((rx - lastRx) / seconds - down);
      up += 0.3 * ((tx - lastTx) / seconds - up);
      lastRx = rx;
      lastTx = tx;
      lastTick = now;
    }
    if (down < 512) down = 0;
    if (up < 512) up = 0;
    return new Popup.Flow(
        a.doneFiles, a.leftFiles, a.fraction, down, up, a.upDone, a.upTotal, a.upFraction);
  }

  static Mood mood(boolean attached, boolean paused, String state, int busy) {
    if (!attached) return Mood.WAIT;
    if (paused) return Mood.OFF;
    if (state.startsWith("Authorization")
        || state.startsWith("Stopped")
        || state.equals("Disconnected")) return Mood.BAD;
    if (state.startsWith("Pending") || state.startsWith("Waiting")) return Mood.WAIT;
    return busy > 0 ? Mood.BUSY : Mood.OK;
  }

  private void refresh() {
    var a = agent;
    String state = a == null ? "" : a.state;
    boolean paused = a != null && a.paused;
    Mood mood = mood(a != null, paused, state, a == null ? 0 : a.busy);
    if (mood == Mood.BUSY) frame = (frame + 1) % 12;
    else if (frame != 0 || shown != mood) frame = 0;
    var text =
        a == null
            ? (ready.isDone() ? "Connecting…" : "Not set up")
            : paused ? "Disconnected" : state.isEmpty() ? "Connecting…" : state;
    status.setLabel(text);
    toggle.setLabel(paused ? "Connect" : "Disconnect");
    toggle.setEnabled(a != null);
    now.setEnabled(a != null && !paused);
    icon.setToolTip("Team Sync · " + text);
    popup.update(
        a != null,
        paused,
        state,
        a == null ? 0 : a.busy,
        a == null ? java.util.List.of() : a.problems,
        flow(a),
        a != null && a.inSync,
        a == null ? "" : a.syncNote);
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
    window.dispose();
  }
}
