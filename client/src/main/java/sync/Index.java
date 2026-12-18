package sync;

import static sync.Client.*;
import static sync.SyncCore.*;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.Normalizer;
import java.util.*;
import java.util.function.*;
import java.util.stream.*;

final class Index {
  private static final class LocalEdit extends IOException {}

  record Entry(String path, Set<Version> heads) {}

  /** Una carpeta es una entrada cuya ruta acaba en "/". Todas comparten esta huella. */
  static final String FOLDER = hash("team-sync:folder".getBytes(java.nio.charset.StandardCharsets.UTF_8));

  static boolean isFolder(String path) {
    return path.endsWith("/");
  }

  record Stamp(long nanos, long size, Object fileKey) {}

  record Journal(Entry before, Entry after) {}

  final Path root, store = HOME.resolve("index"), journal = HOME.resolve("pending.json");
  final String id;
  final ContentStore content;
  final Map<String, Entry> entries = new TreeMap<>();
  final Exclusions excluded = new Exclusions(Client.exclude);
  /** Entradas que aquí solo se conocen: están excluidas y su archivo no se toca. */
  private final Set<String> detached = new TreeSet<>();
  /** Lo que el recorrido no pudo leer. Se rehace en cada recorrido. */
  final Map<String, String> blocked = new TreeMap<>();
  /** Lo que falló al sincronizar, con su próximo reintento. */
  final Map<String, Problem> problems = new TreeMap<>();
  long revision;

  record Activity(String action, String path, long time) {}

  /** Lo hecho en este equipo que aún no se ha contado al servidor. Acotado y solo en memoria. */
  final Deque<Activity> activity = new ArrayDeque<>();

  private void record(Entry before, String path) {
    if (!Client.reportActivity || path.contains(".sync-conflict-")) return;
    String action =
        main(entries.get(path)) == null ? "delete" : main(before) == null ? "create" : "update";
    if (activity.size() >= 5000) activity.removeFirst();
    activity.addLast(new Activity(action, path, System.currentTimeMillis()));
  }
  /** Milisegundos que tardó el último recorrido de la carpeta. */
  long walkCost;
  final Map<String, Stamp> stamps = new HashMap<>();
  final Set<String> dirty = new HashSet<>();
  final Map<String, String> aliases = new HashMap<>();
  final Set<String> warnings = new TreeSet<>();
  final Map<Path, WatchKey> watched = new HashMap<>();
  final WatchService watcher = FileSystems.getDefault().newWatchService();
  long sequence;
  String summary;

  record Problem(String message, long retryAt, long delay) {}

  void fail(String path, Exception e) {
    var before = problems.get(path);
    long delay = before == null ? 15_000 : Math.min(before.delay * 2, 600_000);
    String message =
        e instanceof AccessDeniedException
            ? "Access denied"
            : e instanceof FileSystemException f && f.getReason() != null
                ? f.getReason()
                : e.getMessage();
    if (before == null) System.out.println("Could not sync: " + path + " | " + message);
    problems.put(path, new Problem(message, System.currentTimeMillis() + delay, delay));
  }

  boolean retryDue(long now) {
    return problems.values().stream().anyMatch(p -> now >= p.retryAt);
  }

  String summary() {
    if (summary == null) {
      StringBuilder buf = new StringBuilder();
      for (Entry e : entries.values()) {
        buf.append(pathHash(e.path));
        e.heads.stream()
            .sorted(
                Comparator.comparing(Version::author)
                    .thenComparingLong(v -> v.clock().get(v.author())))
            .forEach(
                v -> {
                  buf.append(new TreeMap<>(v.clock()))
                      .append(v.author())
                      .append(v.modifiedMs())
                      .append(v.sha256().orElse("-"))
                      .append(';');
                });
      }
      summary = pathHash(buf.toString());
    }
    return summary;
  }

  Index(Profile p) throws Exception {
    content = new ContentStore(HOME, FILE_LIMIT);
    root = Path.of(p.root());
    id = p.id();
    Files.createDirectories(store);
    try (var files = Files.list(store)) {
      for (Path f : files.filter(x -> x.toString().endsWith(".json")).toList()) {
        Entry e;
        try {
          e = JSON.readValue(f.toFile(), Entry.class);
        } catch (RuntimeException broken) {
          // Un corte de luz puede dejarlo a medias. Se vuelve a recibir de los demás equipos.
          Files.deleteIfExists(f);
          continue;
        }
        entries.put(e.path, e);
        for (var v : e.heads) sequence = Math.max(sequence, v.clock().getOrDefault(id, 0L));
      }
    }
    loadExclusions();
    restoreRoot();
    for (var e : entries.values())
      if (main(e) != null) aliases.put(e.path.toLowerCase(Locale.ROOT), e.path);
    purge(Client.trashDays);
    Journal pending = null;
    if (Files.exists(journal)) {
      try {
        pending = JSON.readValue(journal.toFile(), Journal.class);
      } catch (RuntimeException broken) {
        // Quedó a medias antes de tocar el archivo: no hay nada que recuperar.
        Files.deleteIfExists(journal);
      }
    }
    if (pending != null) {
      Journal j = pending;
      String path = j.after.path;
      String actual = readHash(checked(path));
      if (Objects.equals(actual, main(j.after))) commit(j.after, false);
      else if (!Objects.equals(actual, main(j.before)))
        throw new IOException("Check a change made during restart: " + path);
      for (var v : j.after.heads) sequence = Math.max(sequence, v.clock().getOrDefault(id, 0L));
      Files.delete(journal);
    }
  }

  /**
   * Lo recién excluido se conserva como dato sin tocar su archivo. Lo que deja de estar excluido se
   * olvida: lo local vuelve a anunciarse y lo que falte se pide a los demás, sin borrar nada.
   */
  private void loadExclusions() throws IOException {
    var file = HOME.resolve("excluded.json");
    if (Files.exists(file))
      detached.addAll(Arrays.asList(JSON.readValue(file.toFile(), String[].class)));
    var counter = HOME.resolve("sequence");
    if (Files.exists(counter))
      reserved = Math.max(reserved, Long.parseLong(Files.readString(counter).trim()));
    sequence = Math.max(sequence, reserved);
    boolean changed = false;
    for (String path : List.copyOf(entries.keySet())) {
      if (excluded.matches(path)) changed |= detached.add(path);
      else if (detached.remove(path)) {
        // El contador se guarda antes de borrar la entrada: nunca se reutiliza.
        save(counter, Long.toString(sequence).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.deleteIfExists(store.resolve(pathHash(path) + ".json"));
        entries.remove(path);
        changed = true;
      }
    }
    if (changed) saveDetached();
  }

  private void saveDetached() throws IOException {
    save(HOME.resolve("excluded.json"), JSON.writeValueAsBytes(detached));
  }

  /**
   * La carpeta desapareció o la vaciaron entera. No son borrados que haya que propagar: se abre de
   * nuevo el índice, que la recrea y pide todo a los demás.
   */
  static final class FolderLost extends IOException {
    FolderLost() {
      super("The synced folder disappeared. It will be downloaded again.");
    }
  }

  private long unmarkedSince;

  /**
   * Si solo falta el marcador se vuelve a escribir, pero no enseguida: un borrado de toda la carpeta
   * suele empezar por él. Con cualquier cosa que falte, no se anota como borrado.
   */
  void validateRoot() throws IOException {
    if (marked()) {
      unmarkedSince = 0;
      return;
    }
    if (!intact()) throw new FolderLost();
    if (unmarkedSince == 0) unmarkedSince = System.currentTimeMillis();
    else if (System.currentTimeMillis() - unmarkedSince >= 5000) mark();
  }

  private boolean marked() {
    try {
      var marker = root.resolve(".sync-root");
      return root.toRealPath().equals(root)
          && Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
          && Files.readString(marker).equals(id);
    } catch (IOException e) {
      return false;
    }
  }

  /** Todo lo sincronizado sigue en su sitio. */
  private boolean intact() {
    return Files.isDirectory(root)
        && entries.values().stream()
            .allMatch(
                e ->
                    main(e) == null
                        || excluded.matches(e.path)
                        || Files.exists(root.resolve(e.path), LinkOption.NOFOLLOW_LINKS));
  }

  private void mark() throws IOException {
    save(root.resolve(".sync-root"), id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  /** Al abrir el índice: deja la carpeta y su marcador listos para sincronizar. */
  private void restoreRoot() throws IOException {
    if (marked()) return;
    boolean kept = intact();
    Files.createDirectories(root);
    if (!root.toRealPath().equals(root))
      throw new IOException("The synced folder is now a link. Sync stopped.");
    if (!kept) forget();
    // El marcador va al final: si esto se interrumpe, se repite entero.
    mark();
  }

  /** Olvida lo que había en la carpeta, sin anotar borrados. El contador nunca retrocede. */
  private void forget() throws IOException {
    if (!entries.isEmpty()) System.out.println("Synced folder was recreated. Downloading again.");
    save(
        HOME.resolve("sequence"),
        Long.toString(sequence).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    Files.deleteIfExists(journal);
    for (String path : entries.keySet())
      Files.deleteIfExists(store.resolve(pathHash(path) + ".json"));
    entries.clear();
    detached.clear();
    Files.deleteIfExists(HOME.resolve("excluded.json"));
  }

  private long lastRootCheck;

  /**
   * Con cientos de archivos por segundo no hace falta mirar el disco en cada uno: se comprueba a lo
   * sumo una vez por segundo. Los borrados siguen llamando a {@link #validateRoot()} cada vez.
   */
  void checkRoot() throws IOException {
    long now = System.currentTimeMillis();
    if (now - lastRootCheck < 1000 && now >= lastRootCheck) return;
    validateRoot();
    lastRootCheck = now;
    if (Files.getFileStore(root).getUsableSpace() < 128L * 1024 * 1024
        || Files.getFileStore(HOME).getUsableSpace() < 128L * 1024 * 1024)
      throw new IOException("Less than 128 MiB free. Sync stopped.");
  }

  /** Solo lo que rompería la carpeta o no puede existir en Windows. Lo demás lo decide el usuario. */
  static boolean allowed(String s) {
    String n = s.toLowerCase(Locale.ROOT);
    return !n.endsWith(".")
        && !n.endsWith(" ")
        && !n.equals(".sync-root")
        && !n.startsWith(".sync-tmp-")
        && !n.matches("(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")
        && !n.isBlank()
        && n.length() <= 255
        && n.chars().noneMatch(c -> c < 32 || "<>:\"/\\\\|?*".indexOf(c) >= 0);
  }

  void alias(String name) throws IOException {
    String key = name.toLowerCase(Locale.ROOT), old = aliases.get(key);
    if (old != null && !old.equals(name) && main(entries.get(old)) != null)
      throw new IOException("Another file differs only in upper or lower case: " + old);
    aliases.put(key, name);
  }

  private static final boolean CHECK_CASE =
      System.getProperty("os.name").startsWith("Windows")
          || System.getProperty("os.name").startsWith("Mac");

  /** En Windows y macOS una ruta con otra capitalización puede apuntar al mismo archivo. */
  private static boolean exactName(Path f) throws IOException {
    return !CHECK_CASE
        || Files.notExists(f, LinkOption.NOFOLLOW_LINKS)
        || f.toRealPath(LinkOption.NOFOLLOW_LINKS).toString().equals(f.toString());
  }

  Path checked(String name) throws IOException {
    if (name == null || name.length() > 1024 || !Normalizer.isNormalized(name, Normalizer.Form.NFC))
      throw new IOException("Invalid path");
    Path path = root;
    String plain = isFolder(name) ? name.substring(0, name.length() - 1) : name;
    for (String part : plain.split("/", -1)) {
      if (!allowed(part)) throw new IOException("Path not allowed");
      path = path.resolve(part);
      if (Files.isSymbolicLink(path)) throw new IOException("Symbolic link rejected");
    }
    if (!path.normalize().startsWith(root)) throw new IOException("Path outside the folder");
    alias(name);
    return path;
  }

  /** Archivos y carpetas que el índice da por existentes y que no están en el disco. */
  int missingOnDisk() {
    int n = 0;
    for (Entry e : entries.values()) {
      if (main(e) == null || excluded.matches(e.path) || detached.contains(e.path)) continue;
      if (!Files.exists(root.resolve(e.path), LinkOption.NOFOLLOW_LINKS)) n++;
    }
    return n;
  }

  static String main(Entry e) {
    return e == null ? null : view(e.heads).main().flatMap(Version::sha256).orElse(null);
  }

  String readHash(Path f) throws IOException {
    if (Files.notExists(f, LinkOption.NOFOLLOW_LINKS)) return null;
    if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("Not a regular file");
    return ContentStore.digest(f);
  }

  static String pathHash(String path) {
    return hash(path.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  /** Hasta dónde se ha reservado el contador, guardado en disco. Así el índice no necesita esperar. */
  private long reserved;

  private long next() throws IOException {
    if (++sequence > reserved) {
      reserved = sequence + 1000;
      save(
          HOME.resolve("sequence"),
          Long.toString(reserved).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    return sequence;
  }

  void commit(Entry e, boolean announce) throws IOException {
    // No se espera al disco: si un corte de luz lo estropea, el archivo se vuelve a anotar o a
    // recibir, y el contador ya está reservado por delante en disco.
    saveFast(store.resolve(pathHash(e.path) + ".json"), JSON.writeValueAsBytes(e));
    summary = null;
    revision++;
    entries.put(e.path, e);
    if (announce) dirty.add(e.path);
  }

  void archive(Entry e) throws IOException {
    var projection = view(e.heads);
    for (var v : projection.copies()) {
      String h = v.sha256().orElseThrow();
      if (!content.contains(h)) continue;
      String name = conflictName(e.path, v);
      // La copia de una copia no se encadena: se guarda en el perfil.
      if (e.path.contains(".sync-conflict-") || !allowed(name.substring(name.lastIndexOf('/') + 1))) {
        var out = HOME.resolve("conflicts").resolve(pathHash(e.path)).resolve(h);
        if (!Files.exists(out)) content.publish(content.object(h), out, h);
        continue;
      }
      // Si ya se creó alguna vez, aunque después se borrara, no se vuelve a crear.
      if (entries.containsKey(name) || excluded.matches(name)) continue;
      Path out = checked(name);
      if (!Files.exists(out)) {
        content.publish(content.object(h), out, h);
        System.out.println("Conflict copy: " + name);
      }
    }
  }

  /** El mismo nombre en todos los equipos: sale de la versión que perdió. */
  static String conflictName(String path, Version v) {
    int slash = path.lastIndexOf('/'), dot = path.lastIndexOf('.');
    if (dot <= slash + 1) dot = path.length();
    String stamp =
        java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(java.time.ZoneOffset.UTC)
            .format(java.time.Instant.ofEpochMilli(v.modifiedMs()));
    String stem = path.substring(slash + 1, dot);
    if (stem.length() > 160) stem = stem.substring(0, 160);
    return path.substring(0, slash + 1)
        + stem
        + ".sync-conflict-"
        + stamp
        + "-"
        + v.author().substring(0, Math.min(6, v.author().length()))
        + path.substring(dot);
  }

  void resolve(String path) throws Exception {
    checkRoot();
    Entry e = entries.get(path);
    if (e == null || e.heads.size() < 2)
      throw new IllegalArgumentException("There are no pending branches");
    local(path, true);
    System.out.println("Local version chosen. Conflict copies remain archived.");
  }

  void local(String path, boolean resolve) throws Exception {
    Path f = checked(path);
    Entry old = entries.get(path);
    if (isFolder(path)) {
      long before = revision;
      folder(path, f, old);
      if (revision != before) record(old, path);
      return;
    }
    // Una carpeta con el mismo nombre significa que el archivo ya no está.
    boolean exists =
        !Files.notExists(f, LinkOption.NOFOLLOW_LINKS)
            && !Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)
            && exactName(f);
    if (exists && Files.size(f) > FILE_LIMIT) {
      warnings.add(path);
      stamps.remove(path);
      if (resolve) throw new IOException("Above the configured limit");
      return;
    }
    warnings.remove(path);
    String digest = exists ? readHash(f) : null;
    if (!resolve && Objects.equals(digest, main(old))) return;
    if (digest != null) content.snapshot(f, digest);
    var bases = old == null ? Set.<Version>of() : old.heads;
    if (!resolve && bases.size() > 1) {
      // Conservar los contenidos perdedores antes de avanzar el vector.
      archive(old);
    }
    long mtime = exists ? Files.getLastModifiedTime(f).toMillis() : System.currentTimeMillis();
    var v = edit(bases, id, next(), mtime, Optional.ofNullable(digest));
    commit(new Entry(path, Set.of(v)), true);
    if (!Objects.equals(digest, main(old))) record(old, path);
  }

  /** Anota que una carpeta se creó o se borró en este equipo. */
  private void folder(String path, Path f, Entry old) throws IOException {
    String now =
        Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS) && exactName(f) ? FOLDER : null;
    if (Objects.equals(now, main(old))) return;
    var bases = old == null ? Set.<Version>of() : old.heads;
    var v = edit(bases, id, next(), System.currentTimeMillis(), Optional.ofNullable(now));
    commit(new Entry(path, Set.of(v)), true);
  }

  /**
   * En Windows basta con vigilar la raíz. Vigilar cada subcarpeta la dejaría abierta e impediría
   * renombrar o mover las carpetas que la contienen.
   */
  private static final boolean WHOLE_TREE = System.getProperty("os.name").startsWith("Windows");

  private WatchKey register(Path dir) throws IOException {
    WatchEvent.Kind<?>[] kinds = {
      StandardWatchEventKinds.ENTRY_CREATE,
      StandardWatchEventKinds.ENTRY_DELETE,
      StandardWatchEventKinds.ENTRY_MODIFY
    };
    return WHOLE_TREE
        ? dir.register(watcher, kinds, com.sun.nio.file.ExtendedWatchEventModifier.FILE_TREE)
        : dir.register(watcher, kinds);
  }

  private void unwatch(Path dir) {
    var key = watched.remove(dir);
    if (key != null) key.cancel();
  }

  /** Si algo cambió desde la última consulta. Lo excluido no cuenta. */
  boolean events() {
    boolean changed = false;
    for (WatchKey k; (k = watcher.poll()) != null; ) {
      for (var ev : k.pollEvents()) {
        if (ev.context() instanceof Path part) {
          Path f = ((Path) k.watchable()).resolve(part);
          String name = root.relativize(f).toString().replace(File.separatorChar, '/');
          if (excluded.matches(name) || part.getFileName().toString().startsWith(".sync-tmp-"))
            continue;
          stamps.remove(name);
          stamps.remove(name + "/");
        }
        changed = true;
      }
      if (!k.reset()) watched.remove((Path) k.watchable());
    }
    return changed;
  }

  private String relative(Path p) {
    return Normalizer.normalize(
        root.relativize(p).toString().replace(File.separatorChar, '/'), Normalizer.Form.NFC);
  }

  /**
   * Recorre la carpeta leyendo solo nombres, fechas y tamaños. El contenido se lee únicamente de lo
   * que cambió.
   */
  boolean scan() throws Exception {
    checkRoot();
    long begin = System.currentTimeMillis();
    Map<String, Stamp> found = new TreeMap<>();
    blocked.clear();
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<>() {
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a)
              throws IOException {
            if (!root.equals(dir)) {
              String path = relative(dir) + "/";
              if (excluded.matches(path)) return FileVisitResult.SKIP_SUBTREE;
              String problem =
                  a.isOther()
                      ? "Links and shortcuts to folders are not synced"
                      : allowed(dir.getFileName().toString()) ? null : "Name not supported";
              if (problem != null) {
                // Las carpetas propias del cliente no son un problema.
                if (!dir.getFileName().toString().startsWith(".sync-tmp-"))
                  blocked.put(path, problem);
                return FileVisitResult.SKIP_SUBTREE;
              }
              found.put(path, new Stamp(0, 0, a.fileKey()));
            }
            if ((!WHOLE_TREE || root.equals(dir)) && !watched.containsKey(dir))
              watched.put(dir, register(dir));
            return FileVisitResult.CONTINUE;
          }

          public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
            String name = f.getFileName().toString();
            if (name.startsWith(".sync-tmp-") || f.equals(root.resolve(".sync-root")))
              return FileVisitResult.CONTINUE;
            String path = relative(f);
            if (excluded.matches(path)) return FileVisitResult.CONTINUE;
            if (!a.isRegularFile()) blocked.put(path, "Links and special files are not synced");
            else if (!allowed(name)) blocked.put(path, "Name not supported");
            else
              found.put(
                  path,
                  new Stamp(
                      a.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS),
                      a.size(),
                      a.fileKey()));
            return FileVisitResult.CONTINUE;
          }

          public FileVisitResult visitFileFailed(Path f, IOException e) throws IOException {
            if (f.equals(root)) throw e;
            // Borrado durante el recorrido: no es un problema.
            if (!(e instanceof NoSuchFileException))
              blocked.put(relative(f), "Could not be read");
            return FileVisitResult.CONTINUE;
          }
        });
    checkRoot();
    long now = System.currentTimeMillis();
    walkCost = now - begin;
    // Indexar lleva tiempo: se hace por tandas para seguir atendiendo a los demás equipos.
    long deadline = now + 1000;
    boolean more = false;
    // Primero lo que desapareció, del final al principio: el contenido antes que su carpeta.
    var known = new ArrayList<>(entries.values());
    Collections.reverse(known);
    for (var e : known) {
      if (!found.containsKey(e.path)
          && main(e) != null
          && !excluded.matches(e.path)
          && !unreadable(e.path)) {
        if (System.currentTimeMillis() > deadline) {
          more = true;
          break;
        }
        // Que falte un archivo solo es un borrado si la carpeta sigue siendo la misma.
        validateRoot();
        stamps.remove(e.path);
        attempt(e.path, now);
      }
    }
    for (var item : found.entrySet()) {
      String path = item.getKey();
      var problem = problems.get(path);
      // Lo que el índice da por borrado se revisa siempre: una carpeta movida y devuelta conserva
      // fechas y tamaños, y en Windows el aviso del sistema no nombra lo que lleva dentro.
      if (!item.getValue().equals(stamps.get(path))
          || (problem == null ? main(entries.get(path)) == null : now >= problem.retryAt)) {
        if (more || System.currentTimeMillis() > deadline) {
          more = true;
          break;
        }
        attempt(path, now);
        stamps.put(path, item.getValue());
      }
    }
    warnings.retainAll(found.keySet());
    problems.keySet().removeIf(p -> !found.containsKey(p) && !entries.containsKey(p));
    return more;
  }

  /** Un archivo que falla no detiene a los demás. */
  private void attempt(String path, long now) throws Exception {
    try {
      local(path, false);
      problems.remove(path);
    } catch (IOException e) {
      checkRoot();
      fail(path, e);
    }
  }

  /** Lo que no se pudo leer no se da por borrado. */
  private boolean unreadable(String path) {
    for (String b : blocked.keySet())
      if (path.equals(b) || path.startsWith(b.endsWith("/") ? b : b + "/")) return true;
    return false;
  }

  private Path trash() {
    return HOME.resolve("deleted").resolve(Long.toString(System.currentTimeMillis()));
  }

  /** Lo borrado por otro equipo se aparta aquí en lugar de desaparecer. */
  private void discard(Path file, Path bin) throws IOException {
    Path target = bin.resolve(root.relativize(file).toString());
    Files.createDirectories(target.getParent());
    Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
  }

  /** Vacía de la papelera lo que tenga más de {@code days} días. Con 0 no se vacía nunca. */
  static void purge(int days) {
    var bin = HOME.resolve("deleted");
    if (days == 0 || !Files.isDirectory(bin)) return;
    long limit = System.currentTimeMillis() - days * 86_400_000L;
    try (var folders = Files.newDirectoryStream(bin)) {
      for (Path folder : folders) {
        String name = folder.getFileName().toString();
        if (!name.matches("\\d{1,18}") || Long.parseLong(name) >= limit) continue;
        try (var walk = Files.walk(folder)) {
          for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
      }
    } catch (IOException e) {
      System.err.println("Could not empty old deleted files. It will be retried.");
    }
  }

  // Devuelve solo los hashes que deben solicitarse al par.
  Set<String> receive(Entry incoming) throws Exception {
    String path = incoming.path;
    Entry old = entries.get(path);
    if (old != null && old.heads.equals(incoming.heads)) return Set.of();
    checkRoot();
    Path f = checked(path);
    if (incoming.heads.isEmpty() || incoming.heads.size() > 64)
      throw new IOException("Too many variants");
    for (var v : incoming.heads)
      if (v.clock().size() > 64
          || v.clock().keySet().stream().anyMatch(k -> !k.matches("[a-f0-9]{64}"))
          || v.clock().getOrDefault(id, 0L) > sequence) throw new IOException("Invalid clock");
    if (excluded.matches(path)) {
      // Se conoce para que los equipos coincidan, pero aquí no se descarga ni se toca.
      var merged = merge(old == null ? Set.of() : old.heads, incoming.heads);
      if (old == null || !merged.equals(old.heads)) {
        if (detached.add(path)) saveDetached();
        commit(new Entry(path, merged), !merged.equals(incoming.heads));
      }
      return Set.of();
    }
    boolean folder = isFolder(path);
    // Una carpeta nueva para este equipo se adopta tal cual, sin crear una versión propia.
    if (!folder || old != null) local(path, false);
    if (warnings.contains(path)) return Set.of();
    old = entries.get(path);
    var merged = merge(old == null ? Set.of() : old.heads, incoming.heads);
    if (old != null && merged.equals(old.heads)) return Set.of();
    if (folder) {
      receiveFolder(path, f, new Entry(path, merged), old, !merged.equals(incoming.heads));
      return Set.of();
    }
    Set<String> need = new HashSet<>();
    for (Version v : merged) v.sha256().filter(h -> !content.contains(h)).ifPresent(need::add);
    if (!need.isEmpty()) return need;
    Entry next = new Entry(path, merged);
    for (var version : merged) {
      if (version.sha256().isPresent()
          && Files.size(content.object(version.sha256().get())) > FILE_LIMIT) {
        warnings.add(path);
        return Set.of();
      }
    }
    archive(next);
    if (Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) return Set.of();
    if (!Objects.equals(main(next), main(old))) {
      if (!Objects.equals(readHash(f), main(old))) return Set.of();
      saveFast(journal, JSON.writeValueAsBytes(new Journal(old, next)));
      if (main(next) == null) {
        if (Files.exists(f) && exactName(f))
          try {
            discard(f, trash());
          } catch (IOException e) {
            Files.deleteIfExists(journal);
            throw e;
          }
      } else {
        Files.createDirectories(f.getParent());
        checked(path);
        String previous = main(old);
        try {
          content.publish(
              content.object(main(next)),
              f,
              main(next),
              () -> {
                checked(path);
                if (!Objects.equals(readHash(f), previous)) throw new LocalEdit();
              });
        } catch (LocalEdit changed) {
          Files.deleteIfExists(journal);
          stamps.remove(path);
          local(path, false);
          return Set.of();
        } catch (IOException e) {
          // Por ejemplo, el archivo está abierto en otro programa: se reintenta más tarde.
          Files.deleteIfExists(journal);
          throw e;
        }
      }
      System.out.println("Applied: " + path);
    }
    // Lo recibido tal cual no se reenvía: quien lo cambió ya avisa a todos. Con veinte equipos,
    // ese eco multiplicaba cada cambio por veinte. Lo que se pierda lo repone el resumen periódico.
    commit(next, !merged.equals(incoming.heads));
    Files.deleteIfExists(journal);
    return Set.of();
  }

  private void receiveFolder(String path, Path f, Entry next, Entry old, boolean announce)
      throws IOException {
    var projection = view(next.heads);
    // Borrado claro: se borra con todo. Si choca con un cambio que quien borró no había visto, solo
    // se borra cuando está vacía.
    boolean gone =
        projection.main().isEmpty() || (projection.deleteConflict() && isEmpty(f));
    if (!gone) {
      // Si todavía hay un archivo con ese nombre, se reintenta cuando llegue su borrado.
      if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return;
      Files.createDirectories(f);
      checked(path);
    } else if (Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS) && exactName(f)) {
      // Los borrados de sus archivos llegan antes que el de la carpeta. Si aún queda alguno de los
      // que se sincronizan, quien borró no lo conocía: no se toca. Cuando lo reciba, la carpeta
      // volverá a existir para todos.
      if (hasSyncedFiles(f)) {
        stamps.remove(path);
        return;
      }
      try {
        remove(f);
      } catch (IOException e) {
        // Por ejemplo, un archivo abierto en otro programa: se reintenta más tarde.
        stamps.remove(path);
        throw e;
      }
    }
    if (!Objects.equals(main(next), main(old))) System.out.println("Applied: " + path);
    commit(next, announce);
    // Deja constancia del borrado por encima de todas las versiones.
    if (gone) folder(path, f, next);
  }

  private boolean hasSyncedFiles(Path dir) throws IOException {
    var found = new boolean[1];
    Files.walkFileTree(
        dir,
        new SimpleFileVisitor<>() {
          public FileVisitResult preVisitDirectory(Path sub, BasicFileAttributes a) {
            return a.isOther() || excluded.matches(relative(sub) + "/")
                ? FileVisitResult.SKIP_SUBTREE
                : FileVisitResult.CONTINUE;
          }

          public FileVisitResult visitFile(Path file, BasicFileAttributes a) {
            String name = file.getFileName().toString();
            if (!a.isRegularFile() || !allowed(name) || excluded.matches(relative(file)))
              return FileVisitResult.CONTINUE;
            found[0] = true;
            return FileVisitResult.TERMINATE;
          }
        });
    return found[0];
  }

  private static boolean isEmpty(Path dir) throws IOException {
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return true;
    try (var inside = Files.list(dir)) {
      return inside.findAny().isEmpty();
    }
  }

  /** Borra una carpeta. Lo que quede dentro, que no se sincroniza, va a la papelera. */
  private void remove(Path folder) throws IOException {
    Path bin = trash();
    Files.walkFileTree(
        folder,
        new SimpleFileVisitor<>() {
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a)
              throws IOException {
            // Una unión de Windows: se quita el enlace, nunca lo que hay al otro lado.
            if (!a.isOther()) return FileVisitResult.CONTINUE;
            Files.delete(dir);
            return FileVisitResult.SKIP_SUBTREE;
          }

          public FileVisitResult visitFile(Path file, BasicFileAttributes a) throws IOException {
            if (a.isRegularFile()) discard(file, bin);
            else Files.delete(file);
            return FileVisitResult.CONTINUE;
          }

          public FileVisitResult postVisitDirectory(Path dir, IOException error)
              throws IOException {
            if (error != null) throw error;
            unwatch(dir);
            Files.delete(dir);
            return FileVisitResult.CONTINUE;
          }
        });
  }
}
