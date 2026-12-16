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

  record Stamp(long nanos, long size, Object fileKey) {}

  record Journal(Entry before, Entry after) {}

  final Path root, store = HOME.resolve("index"), journal = HOME.resolve("pending.json");
  final String id;
  final ContentStore content;
  final Map<String, Entry> entries = new TreeMap<>();
  final Map<String, Stamp> stamps = new HashMap<>();
  final Set<String> dirty = new HashSet<>();
  final Map<String, String> aliases = new HashMap<>();
  final Set<String> warnings = new TreeSet<>();
  final Set<Path> watched = new HashSet<>();
  final WatchService watcher = FileSystems.getDefault().newWatchService();
  long sequence;
  String summary;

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
    validateRoot();
    Files.createDirectories(store);
    try (var files = Files.list(store)) {
      for (Path f : files.filter(x -> x.toString().endsWith(".json")).toList()) {
        Entry e = JSON.readValue(f.toFile(), Entry.class);
        entries.put(e.path, e);
        alias(e.path);
        for (var v : e.heads) sequence = Math.max(sequence, v.clock().getOrDefault(id, 0L));
      }
    }
    if (Files.exists(journal)) {
      Journal j = JSON.readValue(journal.toFile(), Journal.class);
      String path = j.after.path;
      String actual = readHash(checked(path));
      if (Objects.equals(actual, main(j.after))) commit(j.after, false);
      else if (!Objects.equals(actual, main(j.before)))
        throw new IOException("Revisar cambio durante reinicio: " + path);
      for (var v : j.after.heads) sequence = Math.max(sequence, v.clock().getOrDefault(id, 0L));
      Files.delete(journal);
    }
  }

  void validateRoot() throws IOException {
    if (!root.toRealPath().equals(root)
        || !Files.isRegularFile(root.resolve(".sync-root"), LinkOption.NOFOLLOW_LINKS)
        || !Files.readString(root.resolve(".sync-root")).equals(id))
      throw new IOException("La carpeta o su marcador desapareció. Se detuvo la sincronización.");
  }

  void checkRoot() throws IOException {
    validateRoot();
    if (Files.getFileStore(root).getUsableSpace() < 128L * 1024 * 1024
        || Files.getFileStore(HOME).getUsableSpace() < 128L * 1024 * 1024)
      throw new IOException("Quedan menos de 128 MiB libres. Sincronización detenida.");
  }

  static boolean allowed(String s) {
    String n = s.toLowerCase(Locale.ROOT);
    return !n.startsWith(".")
        && !n.endsWith(".")
        && !n.endsWith(" ")
        && !n.equals("node_modules")
        && !n.matches(".*\\.(pem|key|p12|pfx|jks|part|tmp)")
        && !n.matches("(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")
        && !n.isBlank()
        && n.length() <= 240
        && n.chars().noneMatch(c -> c < 32 || "<>:\"/\\\\|?*".indexOf(c) >= 0);
  }

  void alias(String name) throws IOException {
    String old = aliases.putIfAbsent(name.toLowerCase(Locale.ROOT), name);
    if (old != null && !old.equals(name))
      throw new IOException("Conflicto entre mayúsculas y minúsculas: " + name);
  }

  Path checked(String name) throws IOException {
    if (name == null || name.length() > 1024 || !Normalizer.isNormalized(name, Normalizer.Form.NFC))
      throw new IOException("Ruta inválida");
    Path path = root;
    for (String part : name.split("/", -1)) {
      if (!allowed(part)) throw new IOException("Ruta no permitida");
      path = path.resolve(part);
      if (Files.isSymbolicLink(path)) throw new IOException("Enlace simbólico rechazado");
    }
    if (!path.normalize().startsWith(root)) throw new IOException("Ruta externa");
    alias(name);
    return path;
  }

  static String main(Entry e) {
    return e == null ? null : view(e.heads).main().flatMap(Version::sha256).orElse(null);
  }

  String readHash(Path f) throws IOException {
    if (Files.notExists(f, LinkOption.NOFOLLOW_LINKS)) return null;
    if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("Archivo no regular");
    return ContentStore.digest(f);
  }

  static String pathHash(String path) {
    return hash(path.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  void commit(Entry e, boolean announce) throws IOException {
    save(store.resolve(pathHash(e.path) + ".json"), JSON.writeValueAsBytes(e));
    summary = null;
    entries.put(e.path, e);
    if (announce) dirty.add(e.path);
  }

  void archive(Entry e) throws IOException {
    var projection = view(e.heads);
    if (!projection.copies().isEmpty() || projection.deleteConflict()) {
      System.out.println("CONFLICTO: " + e.path + " | copias en " + HOME.resolve("conflicts"));
      for (var v : projection.copies()) {
        String h = v.sha256().orElseThrow();
        var out = HOME.resolve("conflicts").resolve(pathHash(e.path)).resolve(h);
        if (!Files.exists(out)) content.publish(content.object(h), out, h);
      }
    }
  }

  void resolve(String path) throws Exception {
    checkRoot();
    Entry e = entries.get(path);
    if (e == null || e.heads.size() < 2)
      throw new IllegalArgumentException("No hay ramas pendientes");
    local(path, true);
    System.out.println("Versión local elegida. Las copias de conflicto permanecen archivadas.");
  }

  void local(String path, boolean resolve) throws Exception {
    Path f = checked(path);
    Entry old = entries.get(path);
    boolean exists = !Files.notExists(f, LinkOption.NOFOLLOW_LINKS);
    if (exists && Files.size(f) > FILE_LIMIT) {
      warnings.add(path);
      stamps.remove(path);
      if (resolve) throw new IOException("Supera el límite configurado");
      return;
    }
    warnings.remove(path);
    String digest = readHash(f);
    if (!resolve && Objects.equals(digest, main(old))) return;
    if (digest != null) content.snapshot(f, digest);
    var bases = old == null ? Set.<Version>of() : old.heads;
    if (!resolve && bases.size() > 1) {
      // Conservar los contenidos perdedores antes de avanzar el vector.
      archive(old);
    }
    long mtime = exists ? Files.getLastModifiedTime(f).toMillis() : System.currentTimeMillis();
    var v = edit(bases, id, ++sequence, mtime, Optional.ofNullable(digest));
    commit(new Entry(path, Set.of(v)), true);
  }

  boolean events() {
    boolean changed = false;
    for (WatchKey k; (k = watcher.poll()) != null; ) {
      changed = true;
      for (var ev : k.pollEvents()) {
        if (ev.kind() == StandardWatchEventKinds.OVERFLOW) stamps.clear();
        else if (ev.context() instanceof Path part) {
          Path f = ((Path) k.watchable()).resolve(part);
          stamps.remove(root.relativize(f).toString().replace(File.separatorChar, '/'));
        }
      }
      if (!k.reset()) watched.remove((Path) k.watchable());
    }
    return changed;
  }

  void scan(boolean full) throws Exception {
    checkRoot();
    Map<String, Stamp> found = new TreeMap<>();
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<>() {
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a)
              throws IOException {
            if (!root.equals(dir) && !allowed(dir.getFileName().toString()))
              return FileVisitResult.SKIP_SUBTREE;
            if (!watched.contains(dir)) {
              dir.register(
                  watcher,
                  StandardWatchEventKinds.ENTRY_CREATE,
                  StandardWatchEventKinds.ENTRY_DELETE,
                  StandardWatchEventKinds.ENTRY_MODIFY);
              watched.add(dir);
            }
            return FileVisitResult.CONTINUE;
          }

          public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
            if (!allowed(f.getFileName().toString())) return FileVisitResult.CONTINUE;
            if (!a.isRegularFile()) throw new IOException("Enlace o archivo especial en carpeta");
            String path =
                Normalizer.normalize(
                    root.relativize(f).toString().replace(File.separatorChar, '/'),
                    Normalizer.Form.NFC);
            if (found.put(
                    path,
                    new Stamp(
                        a.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS),
                        a.size(),
                        a.fileKey()))
                != null) throw new IOException("Colisión Unicode");
            if (!Files.isSameFile(f, checked(path)))
              throw new IOException("Ruta Unicode incompatible");
            return FileVisitResult.CONTINUE;
          }
        });
    checkRoot();
    for (var item : found.entrySet()) {
      String path = item.getKey();
      if (full || !item.getValue().equals(stamps.get(path))) {
        local(path, false);
        stamps.put(path, item.getValue());
      }
    }
    for (var e : List.copyOf(entries.values())) {
      if (!found.containsKey(e.path) && main(e) != null) {
        stamps.remove(e.path);
        local(e.path, false);
      }
    }
    warnings.retainAll(found.keySet());
  }

  // Devuelve solo los hashes que deben solicitarse al par.
  Set<String> receive(Entry incoming) throws Exception {
    String path = incoming.path;
    Entry old = entries.get(path);
    if (old != null && old.heads.equals(incoming.heads)) return Set.of();
    checkRoot();
    Path f = checked(path);
    if (incoming.heads.isEmpty() || incoming.heads.size() > 64)
      throw new IOException("Demasiadas variantes");
    for (var v : incoming.heads)
      if (v.clock().size() > 64
          || v.clock().keySet().stream().anyMatch(k -> !k.matches("[a-f0-9]{64}"))
          || v.clock().getOrDefault(id, 0L) > sequence) throw new IOException("Reloj inválido");
    local(path, false);
    if (warnings.contains(path)) return Set.of();
    old = entries.get(path);
    var merged = merge(old == null ? Set.of() : old.heads, incoming.heads);
    if (old != null && merged.equals(old.heads)) return Set.of();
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
    if (!Objects.equals(main(next), main(old))) {
      if (!Objects.equals(readHash(f), main(old))) return Set.of();
      save(journal, JSON.writeValueAsBytes(new Journal(old, next)));
      if (main(next) == null) Files.deleteIfExists(f);
      else {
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
        }
      }
      System.out.println("Aplicado: " + path);
    }
    commit(next, true);
    Files.deleteIfExists(journal);
    return Set.of();
  }
}
