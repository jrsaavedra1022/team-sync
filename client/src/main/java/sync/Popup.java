package sync;

import static sync.Client.*;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.io.IOException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Locale;
import javax.net.ssl.SSLException;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/**
 * Contenido de la ventana que abre el icono de bandeja. Sin perfil pide las credenciales; con perfil
 * muestra un interruptor para conectar y desconectar.
 */
final class Popup extends JPanel {
  static final Color BLUE = new Color(0x2F7DE1);
  private static final Color BACK = new Color(0x0B0D10);
  private static final Color FIELD = new Color(0x1C2026);
  private static final Color FOOTER = new Color(0x2A2F36);
  private static final Color TEXT = Color.WHITE;
  private static final Color MUTED = new Color(0x9AA3AE);
  private static final Color ERROR = new Color(0xFF7B72);

  /** Lo que la ventana le pide al icono de bandeja. */
  interface Host {
    void enrolled(Profile profile);

    void save(Profile updated);

    void unlink(Profile profile);

    void syncNow();

    void hide();

    void quit();

    /** La vista cambió de alto. */
    void resized();
  }

  private final CardLayout cards = new CardLayout();
  private final JPanel body = new JPanel(cards);
  private final Host host;
  private Profile profile;
  private String view;
  private int baseHeight;

  // Ajustes
  private final JTextField editServer = field(new JTextField());
  private final JTextField editName = field(new JTextField());
  private final JTextField currentFolder = field(new JTextField());
  private final JTextField currentUser = field(new JTextField());
  private final Message notice = new Message();
  private final JButton updateButton = button("Check for updates");
  private final JLabel updateNote = label(" ", 12, MUTED);
  private final Bar updateBar = new Bar();
  private final JButton loginUpdate = link("Check for updates", () -> {});
  private Updater.Release found;
  private final JTextField maxSize = field(new JTextField(5));
  private final JTextField checkEvery = field(new JTextField(5));
  private final JTextField partialHours = field(new JTextField(5));
  private final JTextField cacheHours = field(new JTextField(5));
  private final JTextField cleanMinutes = field(new JTextField(5));
  private final Message advancedNotice = new Message();
  private final JTextField trashDays = field(new JTextField(5));
  private final JTextArea rules = new JTextArea();
  private final JButton issues = link("", () -> showProblems());
  private final JTextArea issueList = new JTextArea();
  private java.util.List<String> problems = java.util.List.of();
  private final JButton gear = link("", this::toggleSettings);
  private final JButton close = new CloseButton();
  private final JButton sync = button("Sync now");
  private final JLabel result = label(" ", 12, MUTED);
  /** Momento del clic en sincronizar, o 0 si no hay ninguno en curso. */
  private long syncStarted;
  private long resultUntil;
  private final JPanel footer = new JPanel(new BorderLayout());

  // Acceso
  private final JTextField server = field(new JTextField());
  private final JTextField name =
      field(new JTextField(System.getenv().getOrDefault("COMPUTERNAME", "")));
  private final JTextField folder = field(new JTextField());
  private final JTextField user = field(new JTextField());
  private final JPasswordField password = field(new JPasswordField());
  private final JCheckBox invite = check("I have an invitation code");
  private final JCheckBox consent = check("Share files already in the folder");
  private final JLabel userLabel = label("Username", 12, MUTED);
  private final JLabel passwordLabel = label("Password", 12, MUTED);
  private final JButton enter = button("Sign in");
  private final Message error = new Message();

  // Selector de carpetas
  private final JTextField location = field(new JTextField());
  private final JTextField newName = field(new JTextField());
  private final JList<Path> folders = new JList<>();
  private final JButton select = button("Select this folder");
  private final Message folderNotice = new Message();
  private Path browsing;

  // Conexión
  final Switch toggle = new Switch();
  private final JLabel title = label("Disconnected", 24, TEXT);
  private final JLabel detail = label(" ", 14, MUTED);
  private final Bar downBar = new Bar();
  private final Bar upBar = new Bar();
  private final JLabel downText = label(" ", 12, TEXT);
  private final JLabel upText = label(" ", 12, TEXT);
  /** Filas de avance visibles: 0, 1 (recibe o envía) o 2 (las dos cosas). */
  private int flowRows;

  /** Lo que se está transfiriendo ahora. {@code left} y {@code fraction} describen la descarga. */
  record Flow(
      int done,
      int left,
      double fraction,
      double down,
      double up,
      int upDone,
      int upTotal,
      double upFraction,
      long downEta,
      long upEta) {
    static final Flow NONE = new Flow(0, 0, 1, 0, 0, 0, 0, 1, -1, -1);

    boolean receiving() {
      return left > 0 || (done > 0 && down >= 1024);
    }

    boolean sending() {
      return upTotal > upDone || (upTotal > 0 && up >= 1024);
    }

    boolean active() {
      return receiving() || sending();
    }
  }

  static String transferLabel(int done, int total, double fraction, double rate, long eta) {
    if (total == 0) return speed(rate);
    String label = done + "/" + total + " · " + percent(fraction, done < total) + "% · " + speed(rate);
    if (eta <= 0 || done >= total) return label;
    String time = eta < 60 ? eta + "s" : eta < 3600 ? (eta + 59) / 60 + "m" : (eta + 3599) / 3600 + "h";
    return label + " · ~" + time + " left";
  }

  static long percent(double fraction, boolean pending) {
    return Math.min(pending ? 99 : 100, Math.round(fraction * 100));
  }

  static String speed(double bytesPerSecond) {
    return bytesPerSecond < 1024 * 1024
        ? String.format(java.util.Locale.ROOT, "%.0f KiB/s", bytesPerSecond / 1024)
        : String.format(java.util.Locale.ROOT, "%.1f MiB/s", bytesPerSecond / 1024 / 1024);
  }

  /** Barra de avance con las esquinas redondas. */
  private static final class Bar extends JComponent {
    private double value;
    private final javax.swing.Timer pulse =
        new javax.swing.Timer(50, e -> {
          if (isShowing()) repaint();
        });

    Bar() {
      setPreferredSize(new Dimension(240, 8));
      setMaximumSize(new Dimension(240, 8));
      setMinimumSize(new Dimension(240, 8));
    }

    @Override
    public void addNotify() {
      super.addNotify();
      pulse.start();
    }

    @Override
    public void removeNotify() {
      pulse.stop();
      super.removeNotify();
    }

    void set(double next) {
      value = Math.max(0, Math.min(1, next));
      repaint();
    }

    @Override
    protected void paintComponent(Graphics g) {
      var g2 = (Graphics2D) g.create();
      g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g2.setColor(FOOTER);
      g2.fillRoundRect(0, 0, getWidth(), getHeight(), getHeight(), getHeight());
      // Siempre se ve un poco de azul, y un destello lo recorre: así se nota que sigue trabajando.
      int w = Math.max((int) Math.round(getWidth() * value), getHeight() * 2);
      g2.setColor(BLUE);
      g2.fillRoundRect(0, 0, w, getHeight(), getHeight(), getHeight());
      g2.setClip(new RoundRectangle2D.Double(0, 0, w, getHeight(), getHeight(), getHeight()));
      int sweep = 70, x = (int) ((System.currentTimeMillis() / 8) % (w + sweep)) - sweep;
      g2.setPaint(
          new GradientPaint(
              x, 0, new Color(255, 255, 255, 0), x + sweep / 2f, 0, new Color(255, 255, 255, 110), true));
      g2.fillRect(x, 0, sweep, getHeight());
      g2.dispose();
    }
  }
  private final JTextField fingerprint = new JTextField();

  Popup(Host host, Profile current) {
    this.host = host;
    this.profile = current;
    // La X flota en la esquina superior derecha, encima de cualquier vista.
    setLayout(
        new BorderLayout() {
          @Override
          public void addLayoutComponent(Component c, Object constraints) {
            if (c != close) super.addLayoutComponent(c, constraints);
          }

          @Override
          public void layoutContainer(Container parent) {
            super.layoutContainer(parent);
            close.setBounds(parent.getWidth() - 36, 8, 28, 28);
          }
        });
    setBackground(BACK);
    setBorder(BorderFactory.createLineBorder(FOOTER));

    var brand = label("TEAM SYNC", 30, BLUE);
    brand.setFont(brand.getFont().deriveFont(Font.BOLD));
    brand.setBorder(new EmptyBorder(16, 0, 6, 0));
    add(brand, BorderLayout.NORTH);

    body.setOpaque(false);
    body.add(loginView(), "login");
    body.add(connectionView(), "main");
    body.add(settingsView(), "settings");
    body.add(confirmView(), "confirm");
    body.add(advancedView(), "advanced");
    body.add(folderView(), "folder");
    body.add(excludeView(), "exclude");
    body.add(problemsView(), "problems");
    add(body, BorderLayout.CENTER);

    footer.setBackground(FOOTER);
    footer.setBorder(new EmptyBorder(8, 12, 8, 12));
    gear.setIcon(new Gear());
    gear.setToolTipText("Settings");
    gear.getAccessibleContext().setAccessibleName("Settings");
    // En el acceso no hay ajustes, pero sí se puede buscar una versión nueva.
    loginUpdate.setForeground(BLUE);
    loginUpdate.setVisible(false);
    loginUpdate.addActionListener(e -> updateClicked());
    var east = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
    east.setOpaque(false);
    east.add(loginUpdate);
    east.add(gear);
    footer.add(east, BorderLayout.EAST);
    var version = label("Version " + Updater.current(), 11, MUTED);
    version.setHorizontalAlignment(SwingConstants.LEFT);
    footer.add(version, BorderLayout.WEST);
    add(footer, BorderLayout.SOUTH);
    close.setToolTipText("Close");
    close.getAccessibleContext().setAccessibleName("Close");
    close.addActionListener(e -> host.hide());
    add(close);
    setComponentZOrder(close, 0);
    // Se cierra con la X o con Esc.
    registerKeyboardAction(
        e -> host.hide(),
        KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
        JComponent.WHEN_IN_FOCUSED_WINDOW);

    showView(current == null ? "login" : "main");
  }

  /** Ajusta el alto de la ventana a la vista y a su mensaje de error, si lo hay. */
  private void fit() {
    Message shown =
        switch (view) {
          case "login" -> error;
          case "settings" -> notice;
          case "advanced", "exclude" -> advancedNotice;
          case "folder" -> folderNotice;
          default -> null;
        };
    int extra = shown == null ? 0 : shown.height();
    setPreferredSize(new Dimension(340, baseHeight + extra));
    revalidate();
    host.resized();
  }

  private void showView(String next) {
    view = next;
    cards.show(body, next);
    footer.setVisible(!next.equals("folder"));
    // En el acceso aún no hay ajustes: el pie solo enseña la versión.
    gear.setVisible(!next.equals("login"));
    loginUpdate.setVisible(next.equals("login") && Updater.supported());
    // Cada vista ocupa solo lo que necesita.
    int height =
        switch (next) {
          case "login" -> 548;
          case "folder" -> 560;
          case "settings" -> 548;
          case "advanced" -> 470;
          case "exclude", "problems" -> 450;
          default -> (problems.isEmpty() ? 370 : 395) + (flowRows == 0 ? 0 : 6 + 40 * flowRows);
        };
    baseHeight = height;
    fit();
  }

  /** Al volver a abrir la ventana se empieza por la conexión, no por donde se quedó. */
  void home() {
    if (profile != null && !view.equals("main")) showView("main");
  }

  void toggleSettings() {
    if (profile == null) return;
    if (!view.equals("main") && !view.equals("login") && !view.equals("folder")) {
      showView("main");
      return;
    }
    editServer.setText(profile.server());
    editName.setText(profile.name());
    currentFolder.setText(profile.root());
    currentFolder.setCaretPosition(0);
    currentUser.setText(account());
    notice.setText("");
    showView("settings");
  }

  private void showAdvanced() {
    var settings = Client.Settings.current();
    var policy = Client.retention != null ? Client.retention : new Retention(72, 24, 60);
    maxSize.setText(String.valueOf(settings.maxFileMiB()));
    checkEvery.setText(String.valueOf(settings.checkSeconds()));
    partialHours.setText(String.valueOf(policy.partialHours()));
    cacheHours.setText(String.valueOf(policy.cacheHours()));
    cleanMinutes.setText(String.valueOf(policy.intervalMinutes()));
    trashDays.setText(String.valueOf(settings.trashDays()));
    advancedNotice.setText("");
    showView("advanced");
  }

  private JPanel tabs(String current) {
    var bar = new JPanel(new GridLayout(1, 3, 4, 0));
    bar.setOpaque(false);
    for (String name : new String[] {"General", "Advanced", "Exclude"}) {
      var tab = button(name);
      tab.setBorder(new EmptyBorder(8, 2, 8, 2));
      if (!name.equals(current)) tab.setBackground(FIELD);
      tab.addActionListener(
          e -> {
            if (name.equals("General")) showView("settings");
            else if (name.equals("Advanced")) showAdvanced();
            else showExclude();
          });
      bar.add(tab);
    }
    return bar;
  }

  private void showExclude() {
    rules.setText(String.join("\n", Client.exclude));
    rules.setCaretPosition(0);
    advancedNotice.setText("");
    showView("exclude");
  }

  private JPanel excludeView() {
    var form = column();
    form.setBorder(new EmptyBorder(0, 28, 10, 28));
    add(form, tabs("Exclude"));
    form.add(Box.createVerticalStrut(12));
    var help =
        label(
            "<html><div style='text-align:center;width:200px'>Not synced on this computer, one per"
                + " line:<br>*.tmp &nbsp; node_modules/ &nbsp; .env</div></html>",
            12,
            MUTED);
    add(form, help);
    form.add(Box.createVerticalStrut(8));
    area(rules);
    form.add(scroll(rules, 190));
    form.add(Box.createVerticalStrut(10));
    var store = button("Save");
    store.addActionListener(e -> storeExclude());
    add(form, store);
    return form;
  }

  private void storeExclude() {
    var now = Client.Settings.current();
    var lines = rules.getText().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
    var settings =
        new Client.Settings(now.maxFileMiB(), now.checkSeconds(), lines, now.trashDays());
    showView("main");
    if (settings.equals(now)) return;
    try {
      Client.save(Client.SETTINGS, JSON.writeValueAsBytes(settings));
    } catch (IOException e) {
      result.setText("Could not save the settings");
      return;
    }
    saved();
    settings.use();
    host.save(profile);
  }

  private void showProblems() {
    issueList.setText(String.join("\n\n", problems));
    issueList.setCaretPosition(0);
    showView("problems");
  }

  private JPanel problemsView() {
    var view = column();
    view.setBorder(new EmptyBorder(4, 28, 10, 28));
    add(view, label("Not synced", 18, TEXT));
    view.add(Box.createVerticalStrut(10));
    area(issueList);
    issueList.setEditable(false);
    issueList.setLineWrap(true);
    issueList.setWrapStyleWord(true);
    view.add(scroll(issueList, 270));
    return view;
  }

  private static void area(JTextArea area) {
    area.setBackground(FIELD);
    area.setForeground(TEXT);
    area.setCaretColor(TEXT);
    area.setFont(new Font("Segoe UI", Font.PLAIN, 13));
    area.setBorder(new EmptyBorder(6, 8, 6, 8));
  }

  private static JScrollPane scroll(JComponent content, int height) {
    var scroll = new JScrollPane(content);
    scroll.setBorder(BorderFactory.createLineBorder(FOOTER));
    scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
    scroll.getVerticalScrollBar().setUI(new DarkScrollBar());
    scroll.getVerticalScrollBar().setPreferredSize(new Dimension(8, 0));
    scroll.getVerticalScrollBar().setUnitIncrement(14);
    scroll.setPreferredSize(new Dimension(284, height));
    scroll.setMaximumSize(new Dimension(284, height));
    scroll.setAlignmentX(CENTER_ALIGNMENT);
    return scroll;
  }

  private void openFolder() {
    try {
      Desktop.getDesktop().open(Path.of(profile.root()).toFile());
    } catch (IOException | IllegalArgumentException | UnsupportedOperationException e) {
      notice.setText("Could not open the folder.");
    }
  }

  private void openDeleted() {
    try {
      var bin = Files.createDirectories(HOME.resolve("deleted"));
      Desktop.getDesktop().open(bin.toFile());
    } catch (IOException | UnsupportedOperationException e) {
      advancedNotice.setText("Deleted files are kept in " + HOME.resolve("deleted"));
    }
  }

  private JPanel advancedView() {
    var form = column();
    form.setBorder(new EmptyBorder(0, 28, 10, 28));
    add(form, tabs("Advanced"));
    form.add(Box.createVerticalStrut(12));
    number(form, "Max file size (MB)", maxSize);
    number(form, "Full folder check every (s)", checkEvery);
    number(form, "Stale downloads (hours)", partialHours);
    number(form, "Unused cache (hours)", cacheHours);
    number(form, "Clean every (minutes)", cleanMinutes);
    number(form, "Keep deleted files (days)", trashDays);
    var open = button("Open deleted files");
    open.setBackground(FOOTER);
    open.addActionListener(e -> openDeleted());
    add(form, open);
    form.add(Box.createVerticalStrut(8));
    var store = button("Save");
    store.addActionListener(e -> storeAdvanced());
    add(form, store);
    form.add(advancedNotice);
    return form;
  }

  private static void number(JPanel form, String text, JTextField input) {
    var line = new JPanel(new BorderLayout(8, 0));
    line.setOpaque(false);
    var title = label(text, 12, MUTED);
    title.setHorizontalAlignment(SwingConstants.LEFT);
    line.add(title, BorderLayout.CENTER);
    input.setHorizontalAlignment(JTextField.RIGHT);
    line.add(input, BorderLayout.EAST);
    add(form, line);
    line.setMaximumSize(new Dimension(Integer.MAX_VALUE, 30));
    form.add(Box.createVerticalStrut(4));
  }

  private void storeAdvanced() {
    Client.Settings settings;
    Retention policy;
    try {
      settings =
          new Client.Settings(read(maxSize), read(checkEvery), Client.exclude, read(trashDays));
      policy = new Retention(read(partialHours), read(cacheHours), read(cleanMinutes));
    } catch (NumberFormatException e) {
      advancedNotice.setText("Use whole numbers only.");
      return;
    } catch (IllegalArgumentException e) {
      advancedNotice.setText(e.getMessage());
      return;
    }
    boolean restart = !settings.equals(Client.Settings.current());
    try {
      Client.save(POLICY, JSON.writeValueAsBytes(policy));
      if (restart) Client.save(Client.SETTINGS, JSON.writeValueAsBytes(settings));
    } catch (IOException e) {
      advancedNotice.setText("Could not save the settings.");
      return;
    }
    Client.retention = policy;
    showView("main");
    saved();
    if (restart) {
      settings.use();
      host.save(profile);
    }
  }

  private static int read(JTextField input) {
    return Integer.parseInt(input.getText().trim());
  }

  private void saved() {
    result.setText("Settings saved");
    resultUntil = System.currentTimeMillis() + 4000;
  }

  /** Tras guardar o desvincular. Sin perfil vuelve al acceso con los datos anteriores. */
  void changed(Profile next, Profile previous) {
    profile = next;
    if (next == null && previous != null) {
      server.setText(previous.server());
      name.setText(previous.name());
      folder.setText(previous.root());
      consent.setSelected(false);
      showView("login");
    } else showView("main");
  }

  private static String account() {
    try {
      var file = HOME.resolve("account");
      return Files.exists(file) ? Files.readString(file) : "—";
    } catch (IOException e) {
      return "—";
    }
  }

  private JPanel settingsView() {
    var form = column();
    form.setBorder(new EmptyBorder(0, 28, 10, 28));
    add(form, tabs("General"));
    form.add(Box.createVerticalStrut(8));
    row(form, label("Server", 12, MUTED), editServer);
    row(form, label("Device name", 12, MUTED), editName);
    currentFolder.setEditable(false);
    currentUser.setEditable(false);
    var open = button("");
    open.setIcon(new FolderIcon());
    open.setBackground(FOOTER);
    open.setBorder(new EmptyBorder(0, 10, 0, 10));
    open.setToolTipText("Open folder");
    open.getAccessibleContext().setAccessibleName("Open folder");
    open.addActionListener(e -> openFolder());
    var synced = new JPanel(new BorderLayout(6, 0));
    synced.setOpaque(false);
    synced.add(currentFolder, BorderLayout.CENTER);
    synced.add(open, BorderLayout.EAST);
    row(form, label("Synced folder", 12, MUTED), synced);
    row(form, label("Username", 12, MUTED), currentUser);
    form.add(Box.createVerticalStrut(8));
    var store = button("Save");
    store.addActionListener(e -> store());
    add(form, store);
    form.add(Box.createVerticalStrut(8));
    var other = button("Change user or folder");
    other.setBackground(FOOTER);
    other.addActionListener(e -> showView("confirm"));
    add(form, other);
    form.add(Box.createVerticalStrut(8));
    updateButton.setBackground(FOOTER);
    updateButton.addActionListener(e -> updateClicked());
    add(form, updateButton);
    updateBar.setAlignmentX(CENTER_ALIGNMENT);
    updateBar.setVisible(false);
    form.add(Box.createVerticalStrut(4));
    form.add(updateBar);
    // Ocupa todo el ancho del formulario para que el texto quede centrado respecto a la barra.
    updateNote.setHorizontalAlignment(SwingConstants.CENTER);
    updateNote.setMaximumSize(new Dimension(Integer.MAX_VALUE, 60));
    form.add(updateNote);
    updateButton.setEnabled(Updater.supported());
    if (!Updater.supported()) updateNote.setText("Updates need the team-sync.jar file.");
    form.add(notice);
    return form;
  }

  private void store() {
    String url, device = editName.getText().trim();
    try {
      url = Client.server(editServer.getText().trim());
    } catch (RuntimeException e) {
      notice.setText("Enter a valid https:// address.");
      return;
    }
    if (device.isEmpty()) {
      notice.setText("Enter a device name.");
      return;
    }
    var p = profile;
    showView("main");
    if (url.equals(p.server()) && device.equals(p.name())) return;
    profile = new Profile(url, device, p.root(), p.token(), p.publicKey(), p.secret());
    saved();
    host.save(profile);
  }

  /** Confirmación dentro de la propia ventana, con el mismo estilo. */
  private JPanel confirmView() {
    var view = column();
    view.setBorder(new EmptyBorder(20, 28, 10, 28));
    add(view, label("Change user or folder?", 18, TEXT));
    view.add(Box.createVerticalStrut(10));
    var text =
        label(
            "<html><div style='text-align:center;width:190px'>This device will stop syncing and"
                + " you will need to sign in again. Your files stay in the folder.</div></html>",
            13,
            MUTED);
    add(view, text);
    view.add(Box.createVerticalStrut(24));
    var yes = button("Continue");
    yes.addActionListener(
        e -> {
          showView("main");
          host.unlink(profile);
        });
    add(view, yes);
    view.add(Box.createVerticalStrut(8));
    var no = button("Cancel");
    no.setBackground(FOOTER);
    no.addActionListener(e -> showView("settings"));
    add(view, no);
    return view;
  }

  private void syncClicked() {
    if (!sync.getForeground().equals(TEXT) || syncStarted != 0) return;
    syncStarted = System.currentTimeMillis();
    resultUntil = 0;
    host.syncNow();
    sync.setText("Syncing…");
    result.setText(" ");
  }

  /** El botón dice que está trabajando y después cómo terminó. */
  private void syncFeedback(boolean connected, String state, int busy, boolean inSync) {
    long now = System.currentTimeMillis();
    if (syncStarted != 0) {
      // Sigue "Syncing…" hasta que de verdad termina; si no se puede confirmar, se dice.
      boolean working = busy > 0 && now - syncStarted < 90_000;
      if (connected && (now - syncStarted < 1500 || working)) return;
      syncStarted = 0;
      sync.setText("Sync now");
      if (!connected) return;
      resultUntil = now + 8000;
      result.setText(
          state.equals("Connected to group")
              ? (inSync
                  ? "Everything is in sync"
                  : "Could not confirm that everything is in sync")
              : state.startsWith("Waiting")
                  ? "No other devices connected"
                  : "Could not sync");
    } else if (now > resultUntil) result.setText(" ");
  }

  /** Refleja el estado del agente en el interruptor y los textos. */
  void update(
      boolean attached,
      boolean paused,
      String state,
      int busy,
      java.util.List<String> failing,
      Flow flow,
      boolean inSync,
      String syncNote) {
    boolean live = attached && !paused && state.equals("Connected to group");
    boolean showDown = live && flow.receiving(), showUp = live && flow.sending();
    boolean showFlow = showDown || showUp;
    if (showDown) {
      int total = flow.done() + flow.left();
      downText.setText("↓ " + transferLabel(flow.done(), total, flow.fraction(), flow.down(), flow.downEta()));
      downBar.set(total > 0 ? flow.fraction() : 0);
    }
    if (showUp) {
      upText.setText("↑ " + transferLabel(flow.upDone(), flow.upTotal(), flow.upFraction(), flow.up(), flow.upEta()));
      upBar.set(flow.upTotal() > 0 ? flow.upFraction() : 0);
    }
    int rows = (showDown ? 1 : 0) + (showUp ? 1 : 0);
    if (rows != flowRows
        || downText.isVisible() != showDown
        || upText.isVisible() != showUp) {
      flowRows = rows;
      downText.setVisible(showDown);
      downBar.setVisible(showDown);
      upText.setVisible(showUp);
      upBar.setVisible(showUp);
      if (view.equals("main")) showView("main");
    }
    if (!failing.equals(problems)) {
      problems = failing;
      issues.setText(
          failing.size() == 1 ? "1 item not synced" : failing.size() + " items not synced");
      issues.setVisible(!failing.isEmpty());
      if (view.equals("main")) showView("main");
    }
    boolean failed = state.startsWith("Authorization") || state.startsWith("Stopped");
    toggle.setEnabled(attached);
    toggle.setSelected(attached && !paused);
    boolean canSync = attached && !paused;
    sync.setBackground(canSync ? BLUE : FOOTER);
    sync.setForeground(canSync ? TEXT : MUTED);
    syncFeedback(canSync, state, busy, inSync);
    String head, text;
    if (!attached) {
      head = "Connecting…";
      text = " ";
    } else if (paused) {
      head = "Disconnected";
      text = failed ? state : "Your folder is not syncing.";
    } else if (state.equals("Connected to group") && !showFlow && !inSync) {
      // Nada se da por sincronizado hasta que los demás equipos lo confirmen.
      head = syncNote.isEmpty() ? "Checking…" : "Not confirmed";
      text = syncNote.isEmpty() ? "Comparing with the other devices." : syncNote;
    } else if (state.equals("Connected to group")) {
      head = showFlow ? "Syncing…" : "Connected";
      text =
          showDown && showUp
              ? "Sending and receiving files."
              : showDown
                  ? "Receiving files from your team."
                  : showUp ? "Sending files to your team." : "Your folder is in sync.<br>" + syncNote;
    } else if (state.startsWith("Waiting")) {
      head = "Connected";
      text = "Waiting for other devices.";
    } else if (state.startsWith("Pending")) {
      head = "Pending";
      text = "The administrator must approve this device.";
    } else {
      head = "Connecting…";
      text = state.equals("Disconnected") ? "No connection. Retrying." : " ";
    }
    title.setText(head);
    detail.setText("<html><div style='text-align:center;width:200px'>" + text + "</div></html>");
    boolean pending = attached && !paused && state.startsWith("Pending");
    fingerprint.setVisible(pending && profile != null);
    if (fingerprint.isVisible()) fingerprint.setText(profile.id());
  }

  private JPanel loginView() {
    var form = column();
    form.setBorder(new EmptyBorder(0, 28, 10, 28));
    row(form, label("Server", 12, MUTED), server);
    row(form, label("Device name", 12, MUTED), name);

    var choose = button("…");
    choose.addActionListener(e -> chooseFolder());
    var picker = new JPanel(new BorderLayout(6, 0));
    picker.setOpaque(false);
    picker.add(folder, BorderLayout.CENTER);
    picker.add(choose, BorderLayout.EAST);
    row(form, label("Folder to sync", 12, MUTED), picker);

    row(form, userLabel, user);
    var eye = button("");
    eye.setIcon(new Eye(false));
    eye.setBackground(FIELD);
    eye.setBorder(new EmptyBorder(0, 10, 0, 10));
    eye.setToolTipText("Show password");
    eye.getAccessibleContext().setAccessibleName("Show or hide what you type");
    final char hidden = password.getEchoChar();
    eye.addActionListener(
        e -> {
          boolean show = password.getEchoChar() != 0;
          password.setEchoChar(show ? 0 : hidden);
          eye.setIcon(new Eye(show));
          eye.setToolTipText(show ? "Hide password" : "Show password");
        });
    var secret = new JPanel(new BorderLayout(6, 0));
    secret.setOpaque(false);
    secret.add(password, BorderLayout.CENTER);
    secret.add(eye, BorderLayout.EAST);
    row(form, passwordLabel, secret);
    invite.addActionListener(
        e -> {
          boolean code = invite.isSelected();
          userLabel.setVisible(!code);
          user.setVisible(!code);
          passwordLabel.setText(code ? "Invitation code" : "Password");
          password.setText("");
        });
    add(form, invite);
    add(form, consent);
    form.add(Box.createVerticalStrut(8));
    add(form, enter);
    form.add(error);
    enter.addActionListener(e -> join());
    password.addActionListener(e -> enter.doClick());
    return form;
  }

  private JPanel connectionView() {
    var view = column();
    fingerprint.setEditable(false);
    fingerprint.setHorizontalAlignment(JTextField.CENTER);
    field(fingerprint).setVisible(false);
    fingerprint.setMaximumSize(new Dimension(280, 30));
    view.add(Box.createVerticalStrut(12));
    for (JComponent c :
        new JComponent[] {toggle, title, detail, downText, downBar, upText, upBar, fingerprint}) {
      c.setAlignmentX(CENTER_ALIGNMENT);
      view.add(c);
      view.add(Box.createVerticalStrut(c == toggle ? 16 : c instanceof Bar ? 8 : 4));
    }
    for (JComponent c : new JComponent[] {downText, downBar, upText, upBar}) c.setVisible(false);
    sync.setAlignmentX(CENTER_ALIGNMENT);
    sync.addActionListener(e -> syncClicked());
    // El botón va debajo del texto de estado.
    result.setAlignmentX(CENTER_ALIGNMENT);
    for (JLabel l : new JLabel[] {result, downText, upText}) {
      l.setHorizontalAlignment(SwingConstants.CENTER);
      l.setMaximumSize(new Dimension(Integer.MAX_VALUE, l.getPreferredSize().height));
    }
    view.add(Box.createVerticalStrut(8));
    view.add(sync);
    view.add(Box.createVerticalStrut(6));
    view.add(result);
    issues.setAlignmentX(CENTER_ALIGNMENT);
    issues.setBackground(BACK);
    issues.setForeground(ERROR);
    issues.setVisible(false);
    view.add(issues);
    return view;
  }

  /**
   * Abre el selector de Windows a partir de la ruta escrita. Si el equipo no lo permite, se usa el
   * de la ventana.
   */
  private void chooseFolder() {
    Path start = Path.of(System.getProperty("user.home"));
    try {
      var text = folder.getText().trim();
      var typed = text.isEmpty() ? start : Path.of(text).toAbsolutePath();
      while (typed != null && !Files.isDirectory(typed)) typed = typed.getParent();
      if (typed != null) start = typed;
    } catch (InvalidPathException e) {
      // Ruta a medio escribir: se empieza en la carpeta personal.
    }
    if (!FolderDialog.available()) {
      browseInside(start);
      return;
    }
    Path from = start;
    var window = SwingUtilities.getWindowAncestor(this);
    // Si la ventana estuviera siempre encima, taparía el diálogo.
    boolean onTop = window != null && window.isAlwaysOnTop();
    if (window != null) window.setAlwaysOnTop(false);
    enter.setEnabled(false);
    new SwingWorker<java.util.Optional<Path>, Void>() {
      protected java.util.Optional<Path> doInBackground() throws Exception {
        return FolderDialog.pick(from);
      }

      protected void done() {
        enter.setEnabled(true);
        if (window != null) {
          window.setAlwaysOnTop(onTop);
          window.setVisible(true);
          window.toFront();
        }
        try {
          get().ifPresent(dir -> folder.setText(dir.toString()));
        } catch (Exception e) {
          System.err.println("Folder dialog: " + e.getCause());
          browseInside(from);
        }
      }
    }.execute();
  }

  private void browseInside(Path start) {
    browse(start);
    showView("folder");
  }

  /** Lista las subcarpetas de {@code dir}; con null, las unidades del equipo. */
  void browse(Path dir) {
    var found = new ArrayList<Path>();
    String problem = "";
    if (dir == null) FileSystems.getDefault().getRootDirectories().forEach(found::add);
    else
      try (var list = Files.newDirectoryStream(dir, Files::isDirectory)) {
        for (var item : list)
          if (!item.getFileName().toString().startsWith(".") && !hidden(item)) found.add(item);
      } catch (IOException | DirectoryIteratorException e) {
        problem = "This folder cannot be opened.";
      }
    found.sort(Comparator.comparing(x -> x.toString().toLowerCase(Locale.ROOT)));
    browsing = dir;
    var model = new DefaultListModel<Path>();
    found.forEach(model::addElement);
    folders.setModel(model);
    location.setText(dir == null ? "This computer" : dir.toString());
    location.setToolTipText(location.getText());
    // En rutas largas interesa el final.
    location.setCaretPosition(location.getText().length());
    newName.setText("");
    folderNotice.setText(problem);
    select.setEnabled(dir != null);
  }

  private static boolean hidden(Path item) {
    try {
      return Files.isHidden(item);
    } catch (IOException e) {
      return true;
    }
  }

  private JPanel folderView() {
    var view = column();
    view.setBorder(new EmptyBorder(0, 28, 10, 28));
    location.setEditable(false);

    var up = button("Up");
    up.setBackground(FOOTER);
    up.addActionListener(
        e -> {
          if (browsing != null) browse(browsing.getParent());
        });
    var top = new JPanel(new BorderLayout(6, 0));
    top.setOpaque(false);
    top.add(location, BorderLayout.CENTER);
    top.add(up, BorderLayout.EAST);
    add(view, top);

    folders.setBackground(FIELD);
    folders.setForeground(TEXT);
    folders.setSelectionBackground(BLUE);
    folders.setSelectionForeground(TEXT);
    folders.setFixedCellHeight(28);
    folders.setFont(new Font("Segoe UI", Font.PLAIN, 13));
    folders.setCellRenderer(
        new DefaultListCellRenderer() {
          @Override
          public Component getListCellRendererComponent(
              JList<?> list, Object value, int index, boolean selected, boolean focus) {
            var path = (Path) value;
            var name = path.getFileName() == null ? path : path.getFileName();
            var cell =
                (JLabel)
                    super.getListCellRendererComponent(list, name, index, selected, focus);
            cell.setIcon(new FolderIcon());
            cell.setIconTextGap(10);
            cell.setBorder(new EmptyBorder(0, 10, 0, 10));
            return cell;
          }
        });
    // Un clic entra en la carpeta, igual que Enter.
    folders.addMouseListener(
        new MouseAdapter() {
          @Override
          public void mouseClicked(MouseEvent e) {
            int row = folders.locationToIndex(e.getPoint());
            if (row >= 0 && folders.getCellBounds(row, row).contains(e.getPoint()))
              browse(folders.getModel().getElementAt(row));
          }
        });
    folders.addKeyListener(
        new KeyAdapter() {
          @Override
          public void keyPressed(KeyEvent e) {
            var chosen = folders.getSelectedValue();
            if (e.getKeyCode() == KeyEvent.VK_ENTER && chosen != null) browse(chosen);
          }
        });
    var scroll = new JScrollPane(folders);
    scroll.setBorder(BorderFactory.createLineBorder(FOOTER));
    scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
    scroll.getVerticalScrollBar().setUI(new DarkScrollBar());
    scroll.getVerticalScrollBar().setPreferredSize(new Dimension(8, 0));
    scroll.getVerticalScrollBar().setUnitIncrement(14);
    scroll.setPreferredSize(new Dimension(284, 240));
    scroll.setAlignmentX(CENTER_ALIGNMENT);
    view.add(Box.createVerticalStrut(8));
    view.add(scroll);
    view.add(Box.createVerticalStrut(10));

    var caption = label("New folder", 12, MUTED);
    caption.setHorizontalAlignment(SwingConstants.LEFT);
    add(view, caption);
    var create = button("Create");
    create.setBackground(FOOTER);
    create.addActionListener(e -> createFolder());
    newName.addActionListener(e -> createFolder());
    var making = new JPanel(new BorderLayout(6, 0));
    making.setOpaque(false);
    making.add(newName, BorderLayout.CENTER);
    making.add(create, BorderLayout.EAST);
    add(view, making);
    view.add(Box.createVerticalStrut(10));

    select.addActionListener(
        e -> {
          folder.setText(browsing.toString());
          showView("login");
        });
    add(view, select);
    view.add(Box.createVerticalStrut(8));
    var cancel = button("Cancel");
    cancel.setBackground(FOOTER);
    cancel.addActionListener(e -> showView("login"));
    add(view, cancel);
    view.add(folderNotice);
    return view;
  }

  private void createFolder() {
    String title = newName.getText().trim();
    if (title.isEmpty() || browsing == null) return;
    try {
      var created = browsing.resolve(title);
      if (!browsing.equals(created.getParent())) throw new InvalidPathException(title, "name");
      Files.createDirectory(created);
      browse(created);
    } catch (IOException | InvalidPathException e) {
      folderNotice.setText("Could not create that folder.");
    }
  }

  private void join() {
    boolean code = invite.isSelected();
    String url = server.getText().trim(), device = name.getText().trim();
    String dir = folder.getText().trim(), login = user.getText().trim();
    String secret = new String(password.getPassword());
    if (url.isEmpty()
        || device.isEmpty()
        || dir.isEmpty()
        || (!code && login.isEmpty())
        || secret.isEmpty()) {
      fail(code ? "Fill in the fields and the code." : "Fill in the fields, username and password.");
      return;
    }
    if (code && !secret.trim().matches("[A-Za-z0-9_-]{32}")) {
      fail("The invitation code is not valid.");
      return;
    }
    enter.setEnabled(false);
    error.setText("");
    new SwingWorker<Profile, Void>() {
      protected Profile doInBackground() throws Exception {
        return enroll(
            url,
            device,
            dir,
            code ? secret.trim() : null,
            code ? null : login,
            code ? null : secret,
            consent.isSelected());
      }

      protected void done() {
        enter.setEnabled(true);
        try {
          profile = get();
          password.setText("");
          if (!code) Client.save(HOME.resolve("account"), login.getBytes(StandardCharsets.UTF_8));
          showView("main");
          host.enrolled(profile);
        } catch (Exception e) {
          System.err.println("Sign in failed: " + e.getCause());
          fail(reason(e.getCause()));
        }
      }
    }.execute();
  }

  static String reason(Throwable e) {
    // Primero toda la cadena: la falta de confianza llega envuelta en una CertificateException.
    for (var cause = e; cause != null; cause = cause.getCause())
      if (cause instanceof CertPathBuilderException)
        return "This computer does not trust the server certificate. Ask the administrator for a"
            + " valid certificate with its full chain, or install the company root certificate"
            + " in Windows.";
    for (var cause = e; cause != null; cause = cause.getCause())
      if (cause instanceof CertificateException)
        return "The server certificate does not match this address or has expired.";
    if (e instanceof SSLException) return "Could not open a secure connection to the server.";
    if (e instanceof ConnectException) return "Could not connect to the server.";
    if ((e instanceof IllegalArgumentException
            || e instanceof IllegalStateException
            || e instanceof IOException && !(e instanceof FileSystemException))
        && e.getMessage() != null) return e.getMessage();
    return "Check the server and the folder.";
  }

  private void fail(String message) {
    error.setText(message);
  }

  private static JPanel column() {
    var p = new JPanel();
    p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
    p.setOpaque(false);
    return p;
  }

  private void updateNote(String text, boolean problem) {
    updateNote.setForeground(problem ? ERROR : MUTED);
    // Sin HTML: el texto plano se centra exactamente con la etiqueta, y si no cabe se acorta.
    updateNote.setText(text);
    updateNote.setToolTipText(text);
  }

  /** El mismo estado en Ajustes (botón y barra) y en el pie del acceso (enlace corto). */
  private void updateState(String button, String note, boolean problem, boolean enabled, int percent) {
    updateButton.setText(button);
    updateButton.setEnabled(enabled);
    updateNote(note, problem);
    updateBar.setVisible(percent >= 0);
    if (percent >= 0) updateBar.set(percent / 100.0);
    loginUpdate.setText(
        problem
            ? (note.startsWith("Could not check") ? "Could not check · retry" : "Update failed · retry")
            : button);
    loginUpdate.setEnabled(enabled);
    loginUpdate.setToolTipText(problem ? note : null);
  }

  /** Busca una versión nueva y, si la hay, la descarga, la comprueba y reinicia el programa. */
  private void updateClicked() {
    if (found == null) {
      updateState("Checking…", "Checking…", false, false, -1);
      new SwingWorker<Updater.Release, Void>() {
        protected Updater.Release doInBackground() throws Exception {
          return Updater.latest();
        }

        protected void done() {
          try {
            var release = get();
            if (release == null || !Updater.newer(release.version(), Updater.current())) {
              updateState(
                  "Check for updates",
                  "You have the latest version (" + Updater.current() + ").",
                  false,
                  true,
                  -1);
              loginUpdate.setText("Latest version");
              return;
            }
            found = release;
            updateState(
                "Update to " + release.version(),
                "Version " + release.version() + " is available.",
                false,
                true,
                -1);
          } catch (Exception e) {
            var cause = e.getCause() == null ? e : e.getCause();
            updateState(
                "Check for updates",
                "Could not check for updates: " + cause.getMessage(),
                true,
                true,
                -1);
          }
        }
      }.execute();
      return;
    }
    var release = found;
    updateState("Downloading… 0%", "Downloading version " + release.version() + "…", false, false, 0);
    new SwingWorker<java.nio.file.Path, Integer>() {
      protected java.nio.file.Path doInBackground() throws Exception {
        return Updater.download(release, p -> publish((int) Math.round(p * 100)));
      }

      protected void process(java.util.List<Integer> chunks) {
        int percent = chunks.get(chunks.size() - 1);
        updateState(
            "Downloading… " + percent + "%",
            "Downloading version " + release.version() + "…",
            false,
            false,
            percent);
      }

      protected void done() {
        try {
          var jar = get();
          updateState("Restarting…", "Team Sync will reopen in a few seconds.", false, false, 100);
          Updater.restartInto(jar, true);
          host.quit();
        } catch (Exception e) {
          var cause = e.getCause() == null ? e : e.getCause();
          found = null;
          updateState("Check for updates", "Could not update: " + cause.getMessage(), true, true, -1);
        }
      }
    }.execute();
  }

  private static void add(JPanel form, JComponent c) {
    c.setAlignmentX(CENTER_ALIGNMENT);
    c.setMaximumSize(new Dimension(Integer.MAX_VALUE, c.getPreferredSize().height + 12));
    form.add(c);
  }

  private static void row(JPanel form, JLabel title, JComponent input) {
    title.setHorizontalAlignment(SwingConstants.LEFT);
    add(form, title);
    add(form, input);
    input.setMaximumSize(new Dimension(Integer.MAX_VALUE, 30));
    form.add(Box.createVerticalStrut(4));
  }

  private static JLabel label(String text, int size, Color color) {
    var l = new JLabel(text, SwingConstants.CENTER);
    l.setFont(new Font("Segoe UI", Font.PLAIN, size));
    l.setForeground(color);
    l.setAlignmentX(CENTER_ALIGNMENT);
    return l;
  }

  private static <T extends JTextField> T field(T f) {
    f.setBackground(FIELD);
    f.setForeground(TEXT);
    f.setCaretColor(TEXT);
    f.setFont(new Font("Segoe UI", Font.PLAIN, 13));
    f.setBorder(
        BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(FOOTER), new EmptyBorder(5, 8, 5, 8)));
    return f;
  }

  private static JCheckBox check(String text) {
    var c = new JCheckBox(text);
    c.setOpaque(false);
    c.setForeground(MUTED);
    c.setFocusPainted(false);
    c.setFont(new Font("Segoe UI", Font.PLAIN, 12));
    return c;
  }

  private static JButton button(String text) {
    var b = new JButton(text);
    b.setUI(new javax.swing.plaf.basic.BasicButtonUI());
    b.setBackground(BLUE);
    b.setForeground(TEXT);
    b.setFocusPainted(false);
    b.setFont(new Font("Segoe UI", Font.BOLD, 13));
    b.setBorder(new EmptyBorder(8, 12, 8, 12));
    return b;
  }

  private static JButton link(String text, Runnable action) {
    var b = button(text);
    b.setBackground(FOOTER);
    b.setBorder(new EmptyBorder(2, 4, 2, 4));
    b.addActionListener(e -> action.run());
    return b;
  }

  /** Texto de error en varias líneas, completo y seleccionable para poder copiarlo. */
  private final class Message extends JTextArea {
    private static final int WIDTH = 284;

    Message() {
      setEditable(false);
      setOpaque(false);
      setLineWrap(true);
      setWrapStyleWord(true);
      setForeground(Popup.ERROR);
      setFont(new Font("Segoe UI", Font.PLAIN, 12));
      setBorder(new EmptyBorder(8, 0, 0, 0));
      setAlignmentX(CENTER_ALIGNMENT);
      apply(0);
    }

    int height() {
      if (getText().isEmpty()) return 0;
      setSize(WIDTH, Short.MAX_VALUE);
      return super.getPreferredSize().height;
    }

    private void apply(int height) {
      var size = new Dimension(WIDTH, height);
      setMinimumSize(size);
      setPreferredSize(size);
      setMaximumSize(size);
    }

    @Override
    public void setText(String text) {
      super.setText(text);
      // Durante la construcción aún no hay vista que ajustar.
      if (view == null) return;
      setPreferredSize(null);
      apply(height());
      fit();
    }
  }

  /** Ojo para mostrar lo escrito; tachado cuando se está viendo. */
  private static final class Eye implements Icon {
    private final boolean slashed;

    Eye(boolean slashed) {
      this.slashed = slashed;
    }

    public int getIconWidth() {
      return 18;
    }

    public int getIconHeight() {
      return 18;
    }

    public void paintIcon(Component c, Graphics graphics, int x, int y) {
      var g = (Graphics2D) graphics.create();
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g.translate(x, y);
      g.setColor(MUTED);
      g.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
      var lid = new Path2D.Double();
      lid.moveTo(1, 9);
      lid.quadTo(9, -1, 17, 9);
      lid.quadTo(9, 19, 1, 9);
      g.draw(lid);
      g.fill(new Ellipse2D.Double(6.5, 6.5, 5, 5));
      if (slashed) {
        g.setColor(FIELD);
        g.setStroke(new BasicStroke(4.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.drawLine(3, 16, 15, 2);
        g.setColor(MUTED);
        g.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.drawLine(3, 16, 15, 2);
      }
      g.dispose();
    }
  }

  /** Icono de carpeta del selector. */
  private static final class FolderIcon implements Icon {
    public int getIconWidth() {
      return 16;
    }

    public int getIconHeight() {
      return 13;
    }

    public void paintIcon(Component c, Graphics graphics, int x, int y) {
      var g = (Graphics2D) graphics.create();
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g.setColor(new Color(0x8FBCF5));
      g.fillRoundRect(x, y, 7, 5, 2, 2);
      g.fillRoundRect(x, y + 2, 16, 11, 3, 3);
      g.dispose();
    }
  }

  /** Barra de desplazamiento fina, sin flechas. */
  private static final class DarkScrollBar extends javax.swing.plaf.basic.BasicScrollBarUI {
    @Override
    protected void configureScrollBarColors() {
      thumbColor = new Color(0x555B64);
      trackColor = FIELD;
    }

    @Override
    protected void paintThumb(Graphics g, JComponent c, Rectangle r) {
      g.setColor(thumbColor);
      g.fillRect(r.x + 1, r.y, r.width - 2, r.height);
    }

    @Override
    protected JButton createDecreaseButton(int orientation) {
      return none();
    }

    @Override
    protected JButton createIncreaseButton(int orientation) {
      return none();
    }

    private static JButton none() {
      var b = new JButton();
      b.setPreferredSize(new Dimension(0, 0));
      return b;
    }
  }

  /** Ruedita de configuración. */
  /** La X de cerrar: gris, y blanca al pasar el ratón. */
  private static final class CloseButton extends JButton {
    private boolean over;

    CloseButton() {
      setOpaque(false);
      setContentAreaFilled(false);
      setBorderPainted(false);
      setFocusPainted(false);
      setFocusable(false);
      setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
      addMouseListener(
          new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
              over = true;
              repaint();
            }

            @Override
            public void mouseExited(MouseEvent e) {
              over = false;
              repaint();
            }
          });
    }

    @Override
    protected void paintComponent(Graphics graphics) {
      var g = (Graphics2D) graphics.create();
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      if (over) {
        g.setColor(FOOTER);
        g.fillOval(0, 0, getWidth(), getHeight());
      }
      g.setColor(over ? TEXT : MUTED);
      g.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
      int c = getWidth() / 2, d = 5;
      g.drawLine(c - d, c - d, c + d, c + d);
      g.drawLine(c - d, c + d, c + d, c - d);
      g.dispose();
    }
  }

  private static final class Gear implements Icon {
    public int getIconWidth() {
      return 18;
    }

    public int getIconHeight() {
      return 18;
    }

    public void paintIcon(Component c, Graphics graphics, int x, int y) {
      var g = (Graphics2D) graphics.create();
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g.translate(x + 9, y + 9);
      var shape = new Area(new Ellipse2D.Double(-6, -6, 12, 12));
      for (int k = 0; k < 8; k++) {
        var tooth = new Rectangle2D.Double(-1.8, -9, 3.6, 5);
        shape.add(
            new Area(AffineTransform.getRotateInstance(k * Math.PI / 4).createTransformedShape(tooth)));
      }
      shape.subtract(new Area(new Ellipse2D.Double(-3, -3, 6, 6)));
      g.setColor(TEXT);
      g.fill(shape);
      g.dispose();
    }
  }

  /** Interruptor grande: azul y a la derecha si está conectado, gris y a la izquierda si no. */
  static final class Switch extends JToggleButton {
    Switch() {
      setPreferredSize(new Dimension(170, 86));
      setMaximumSize(getPreferredSize());
      setContentAreaFilled(false);
      setBorderPainted(false);
      setFocusPainted(false);
      setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
      getAccessibleContext().setAccessibleName("Connect or disconnect");
    }

    @Override
    protected void paintComponent(Graphics graphics) {
      var g = (Graphics2D) graphics.create();
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      int w = getWidth(), h = getHeight(), knob = h - 16;
      g.setColor(isSelected() ? BLUE : new Color(0x555B64));
      g.fill(new RoundRectangle2D.Double(0, 0, w, h, h, h));
      g.setColor(Color.WHITE);
      g.fill(new Ellipse2D.Double(isSelected() ? w - knob - 8 : 8, 8, knob, knob));
      g.dispose();
    }
  }
}
