package sync;

import static sync.Client.*;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.stream.Stream;
import java.util.function.Predicate;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.*;
import javax.crypto.spec.*;

final class Agent {
  record Header(
      String kind, Index.Entry entry, String digest, long offset, long size, String checksum) {
    Header(String kind, Index.Entry entry, String digest) {
      this(kind, entry, digest, 0, 0, null);
    }
  }

  static final int MAX_OUTSTANDING = 32;
  static final int MAX_ACTIVE = 16;

  static final class Transfer {
    final Index.Entry entry;
    final ContentStore.Download download;
    final TransferMeter.Window window = new TransferMeter.Window();
    long requested;
    long lastProgress = System.nanoTime();

    Transfer(Index.Entry entry, ContentStore.Download download) {
      this.entry = entry;
      this.download = download;
      requested = download.offset();
    }
  }

  record Keys(SecretKeySpec out, SecretKeySpec in) {}

  record Request(String peer, String path, String digest) {}

  final Profile profile;
  Index index;
  final String self;
  final Map<String, Keys> peers = new HashMap<>();
  final Map<Request, Index.Entry> pending = new LinkedHashMap<>();
  final Map<Request, Transfer> active = new LinkedHashMap<>();
  final Map<String, String> oversized = new TreeMap<>();
  long blocksReceived, resumedBytes;
  /**
   * Lo recibido espera aquí, con un tope de memoria. Leer no puede depender de que este equipo
   * termine de enviar: con muchos equipos se esperaban unos a otros hasta cortarse la conexión.
   */
  final BlockingQueue<byte[]> inbox = new LinkedBlockingQueue<>();

  private static final int INBOX_BYTES = 12 * 1024 * 1024;
  private final Semaphore space = new Semaphore(INBOX_BYTES);
  WebSocket socket;
  long nextStats, nextScan, fullScan, nextPeers, nextFull, nextReport, nextPing;
  volatile String state = "";
  /** Controles manuales, usados por el icono de bandeja y por el panel local. */
  volatile boolean paused, syncNow;
  private boolean refresh;
  private long lastScan;
  private boolean changed;

  // Avance de lo que se está recibiendo, para la ventana. Solo los escribe el hilo del agente.
  /** Archivos recibidos en la tanda actual, y los que quedan. */
  volatile int doneFiles, leftFiles;
  /** Avance de la tanda, de 0 a 1, contando lo ya descargado de cada archivo en curso. */
  volatile double fraction;
  /** Lo mismo para lo que se envía a los demás equipos. */
  volatile int upDone, upTotal;

  volatile double upFraction;
  final TransferMeter down = new TransferMeter();
  final TransferMeter up = new TransferMeter();
  private double downPeak;
  private final UploadProgress uploads = new UploadProgress();

  /** Only requested files count. One entry per unfinished transfer, never per block. */
  static final class UploadProgress {
    private record Part(long end, long size) {}

    long remaining() {
      long bytes = 0;
      for (Part part : partial.values()) bytes += part.size - part.end;
      return bytes;
    }

    private final Map<Request, Part> partial = new HashMap<>();
    private int finished;
    private double peak;
    private long last;

    void sent(Request request, long end, long size, long now) {
      if (partial.isEmpty() && finished > 0 && (now - last > 3000 || peak >= 1)) clear();
      last = now;
      if (end >= size) {
        partial.remove(request);
        finished++;
      } else {
        partial.merge(request, new Part(end, size), (a, b) -> a.end >= b.end ? a : b);
      }
    }

    void expire(long now) {
      if (now - last > 3000 && total() > 0) clear();
    }

    void clear() {
      partial.clear();
      finished = 0;
      peak = 0;
    }

    int total() {
      return finished + partial.size();
    }

    double fraction() {
      if (partial.isEmpty()) return peak = total() == 0 ? 0 : 1;
      double sum = finished;
      for (Part part : partial.values()) sum += (double) part.end / part.size;
      return peak = Math.max(peak, sum / total());
    }
  }
  /** Comprobación de que todos los equipos conectados tienen lo mismo. */
  volatile boolean inSync;

  /** Si no se pudo confirmar con algún equipo, qué pasa; vacío si todo va bien. */
  volatile String syncNote = "";

  private int missingFiles;
  private long missingChecked, missingRetry;
  private boolean verifySent;
  private long verifyAt;
  private final Map<String, Long> verified = new HashMap<>();
  private final Map<String, String> owed = new HashMap<>();
  /** Bytes recibidos y enviados desde que arrancó; la ventana calcula la velocidad. */
  volatile long rxBytes, txBytes;
  /** Cuándo terminó la última tanda, o 0. */
  volatile long finishedAt;

  private int completed;
  /** Entradas pendientes de anunciar a cada par. Repetir un anuncio no alarga la cola. */
  private final Map<String, LinkedHashSet<String>> outbox = new HashMap<>();
  /** Última vez que llegó o se pidió algo nuevo, y cuándo se puede volver a comparar todo. */
  private long lastNews, nextExchange;

  /** Último intercambio completo con cada par que no llegó a igualar los índices. */
  private record Mismatch(String digests, long next, long delay) {}

  private final Map<String, Mismatch> mismatches = new HashMap<>();
  /** Termina {@link #run} para aplicar un cambio de configuración. */
  volatile boolean stopped;

  volatile int busy;

  Agent(Profile p) throws Exception {
    profile = p;
    self = p.id();
    index = new Index(p);
  }

  class Incoming implements WebSocket.Listener {
    final ByteArrayOutputStream chunks = new ByteArrayOutputStream();

    public CompletionStage<?> onBinary(WebSocket s, ByteBuffer data, boolean last) {
      if (chunks.size() + data.remaining() > ContentStore.MAX_FRAME) {
        s.abort();
        return null;
      }
      byte[] block = new byte[data.remaining()];
      data.get(block);
      chunks.writeBytes(block);
      if (last) {
        try {
          byte[] message = chunks.toByteArray();
          space.acquire(message.length);
          inbox.add(message);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          s.abort();
        }
        chunks.reset();
      }
      s.request(1);
      return null;
    }

    public void onError(WebSocket s, Throwable t) {
      s.abort();
    }
  }

  /** Espera hasta que pase el tiempo, o hasta que se pida sincronizar o pausar. */
  boolean nap(long ms) throws InterruptedException {
    long end = System.currentTimeMillis() + ms;
    while (System.currentTimeMillis() < end && !paused && !stopped) {
      if (syncNow) {
        syncNow = false;
        return true;
      }
      Thread.sleep(Math.min(200, Math.max(1, end - System.currentTimeMillis())));
    }
    return false;
  }

  void report(String status) throws Exception {
    // Mientras se compara con los demás equipos también se está trabajando.
    busy = pending.size() + active.size() + (!inSync && !peers.isEmpty() ? 1 : 0);
    if (!status.equals(state)) {
      System.out.println(status);
      state = status;
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("reclaimedBytes", reclaimed);
    m.put("time", Instant.now().toString());
    m.put("state", status);
    m.put(
        "progress",
        Map.of(
            "done", doneFiles,
            "left", leftFiles,
            "fraction", fraction,
            "rxBytes", rxBytes,
            "txBytes", txBytes,
            "upDone", upDone,
            "upTotal", upTotal,
            "upFraction", upFraction,
            "inSync", inSync,
            "syncNote", syncNote));
    int window = active.values().stream().mapToInt(t -> t.window.blocks(active.size())).max().orElse(0);
    m.put("transferMetrics", Map.of(
        "downloadBytesPerSecond", down.rate,
        "uploadBytesPerSecond", up.rate,
        "downloadEtaSeconds", down.eta,
        "uploadEtaSeconds", up.eta,
        "windowBlocks", window,
        "inFlightBlocks", outstanding()));
    m.put("onlinePeers", peers.size());
    // Contar recorre todo el índice: solo cuando cambió.
    if (counted != index.revision) {
      counted = index.revision;
      var live =
          index.entries.values().stream()
              .filter(e -> !Index.isFolder(e.path()) && !index.excluded.matches(e.path()))
              .toList();
      files = live.stream().filter(e -> Index.main(e) != null).count();
      conflicts =
          live.stream()
              .filter(
                  e -> {
                    var v = SyncCore.view(e.heads());
                    return v.deleteConflict() || !v.copies().isEmpty();
                  })
              .map(Index.Entry::path)
              .toList();
    }
    m.put("files", files);
    problems = problemList();
    m.put("problems", problems);
    m.put("pendingRequests", pending.size());
    m.put("maxFileMiB", FILE_LIMIT / ContentStore.MIB);
    m.put("skippedLocal", List.copyOf(index.warnings));
    m.put("skippedRemote", List.copyOf(oversized.keySet()));
    m.put(
        "transfers",
        active.entrySet().stream()
            .map(
                e ->
                    Map.of(
                        "path",
                        e.getKey().path,
                        "bytes",
                        e.getValue().download.offset(),
                        "totalBytes",
                        e.getValue().download.total()))
            .toList());
    m.put("blocksReceived", blocksReceived);
    m.put("resumedBytes", resumedBytes);
    m.put("conflicts", conflicts);
    statusFile.publish(m);
    if (socket != null && !socket.isOutputClosed() && System.currentTimeMillis() >= nextStats) {
      nextStats = System.currentTimeMillis() + 10000;
      var stats =
          Map.of(
              "files",
              m.get("files"),
              "pending",
              pending.size(),
              "skipped",
              index.warnings.size() + oversized.size(),
              "conflicts",
              ((List<?>) m.get("conflicts")).size(),
              "reportedAt",
              0);
      var req =
          request(profile, "/v1/me/status")
              .header("Authorization", "Bearer " + profile.token())
              .header("Content-Type", "application/json")
              .PUT(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(stats)))
              .build();
      HTTP.sendAsync(req, HttpResponse.BodyHandlers.discarding());
    }
  }

  private long nextCleanup;
  private long counted = -1, files;
  private List<String> conflicts = List.of();
  private final StatusFile statusFile = new StatusFile(HOME.resolve("status.json"));

  /** A Windows reader can lock the status file. Never interrupt a transfer over telemetry. */
  static final class StatusFile {
    private final Path path;
    private Map<String, Object> written;
    private boolean warned;

    StatusFile(Path path) {
      this.path = path;
    }

    void publish(Map<String, Object> status) {
      var content = new LinkedHashMap<>(status);
      content.remove("time");
      if (!warned && content.equals(written)) return;
      byte[] bytes = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(status);
      try {
        saveFast(path, bytes);
        written = content;
        warned = false;
      } catch (IOException e) {
        if (!warned) System.err.println("Cannot update status.json. Will retry on the next report.");
        warned = true;
      }
    }
  }
  /** Lo que no se está sincronizando y por qué, para mostrarlo en la ventana. */
  volatile List<String> problems = List.of();

  private List<String> problemList() {
    var all = new TreeMap<String, String>();
    index.warnings.forEach(p -> all.put(p, "Larger than the size limit"));
    oversized.keySet().forEach(p -> all.put(p, "Larger than the size limit"));
    index.blocked.forEach(all::put);
    index.problems.forEach((p, problem) -> all.put(p, problem.message()));
    return all.entrySet().stream().map(e -> e.getKey() + " — " + e.getValue()).toList();
  }
  private long reclaimed;
  private Retention previous;

  void maintain(long now) {
    var policy = retention;
    if (now < nextCleanup && policy.equals(previous)) return;
    previous = policy;
    nextCleanup = now + TimeUnit.MINUTES.toMillis(policy.intervalMinutes());
    Index.purge(Client.trashDays);
    Set<String> keep = new HashSet<>();
    index.entries.values().forEach(e -> protect(e, keep));
    pending.values().forEach(e -> protect(e, keep));
    active.values().forEach(t -> protect(t.entry, keep));
    try {
      reclaimed += policy.clean(HOME, keep, Instant.ofEpochMilli(now));
    } catch (IOException e) {
      System.err.println("Profile cleanup did not finish. It will be retried.");
    }
  }

  private static void protect(Index.Entry entry, Set<String> keep) {
    entry.heads().forEach(v -> v.sha256().ifPresent(keep::add));
  }

  void run() throws Exception {
    System.out.println("Fingerprint: " + self + " | " + index.root);
    System.out.println("File size limit: " + FILE_LIMIT / ContentStore.MIB + " MiB");
    int delay = 1;
    while (!stopped) {
      try {
        maintain(System.currentTimeMillis());
        index.checkRoot();
        if (paused) {
          syncNow = false;
          if (!"Paused".equals(state)) report("Paused");
          Thread.sleep(500);
          continue;
        }
        var config = me(profile);
        if (!config.approved()) {
          report("Pending approval");
          nap(3000);
          continue;
        }
        // Solo se relee el contenido de lo que cambió desde la última vez.
        changed = true;
        lastScan = 0;
        mismatches.clear();
        URI link = URI.create(profile.server().replaceFirst("^http", "ws") + "/v2/link");
        socket =
            HTTP.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + profile.token())
                .header("X-Sync-Name", profile.name())
                .header("X-Sync-Key", profile.publicKey())
                .buildAsync(link, new Incoming())
                .join();
        nextStats = nextPeers = nextFull = nextReport = nextPing = 0;
        fullScan = System.currentTimeMillis() + checkSeconds * 1000L;
        delay = 1;
        while (!paused && !stopped && !socket.isInputClosed() && !socket.isOutputClosed()) {
          long now = System.currentTimeMillis();
          maintain(now);
          if (syncNow) {
            // Sincronizar ahora: escaneo completo y, con cada par, intercambio de todo el índice
            // aunque los resúmenes coincidan. Después hay que volver a confirmarlo con todos.
            syncNow = false;
            verifySent = false;
            inSync = false;
            missingRetry = 0;
            refresh = true;
            index.stamps.clear();
            mismatches.clear();
            index.problems.clear();
            changed = true;
            lastScan = 0;
            fullScan = 0;
            nextFull = 0;
            nextPeers = 0;
            nextReport = 0;
          }
          // La carpeta solo se recorre si hubo cambios, toca reintentar o la revisión periódica.
          // Con cambios continuos, la pausa crece con lo que tarda en recorrerla.
          changed |= index.events();
          if ((changed || now >= fullScan || index.retryDue(now))
              && now >= lastScan + Math.max(500, 10 * index.walkCost)) scan();
          boolean all = now >= nextFull;
          if (now >= nextPeers) {
            index.validateRoot();
            Me m = me(profile);
            if (!m.approved()) throw new SecurityException("Permission revoked");
            Set<String> present = new HashSet<>();
            for (Peer p : m.peers()) {
              present.add(p.id());
              if (!peers.containsKey(p.id())) {
                peers.put(
                    p.id(),
                    new Keys(key(profile, p, m.group(), true), key(profile, p, m.group(), false)));
                if (!all) send(p.id(), new Header("summary", null, index.summary()), new byte[0]);
              }
            }
            peers.keySet().retainAll(present);
            pending.keySet().removeIf(k -> !present.contains(k.peer));
            active
                .entrySet()
                .removeIf(
                    e ->
                        !present.contains(e.getKey().peer)
                            || System.nanoTime() - e.getValue().lastProgress
                                > TimeUnit.SECONDS.toNanos(30));
            pump();
            nextPeers = now + 3000;
          }
          if (now >= nextPing) {
            socket.sendPing(ByteBuffer.wrap(new byte[] {1})).orTimeout(8, TimeUnit.SECONDS).join();
            nextPing = now + 20000;
          }
          report(now);
          if (!index.dirty.isEmpty()) lastNews = now;
          if (all || !index.dirty.isEmpty()) {
            if (all) {
              nextFull = now + 15000;
            }
            for (String peer : peers.keySet()) {
              if (all && quiet())
                send(peer, new Header("summary", null, index.summary()), new byte[0]);
              mismatches.keySet().retainAll(peers.keySet());
              if (!index.dirty.isEmpty())
                announce(peer, index.dirty.stream().map(index.entries::get).toList());
            }
            index.dirty.clear();
          }
          if (refresh && all) {
            refresh = false;
            for (String peer : peers.keySet()) {
              announce(peer, index.entries.values());
              // Un resumen vacío nunca coincide: el par responde con todas sus entradas.
              send(peer, new Header("fetch", null, ""), new byte[0]);
            }
          }
          flush();
          progress(now);
          verifySync(now);
          // Short transfers can finish between two idle status reports.
          boolean transferring = !active.isEmpty() || upDone < upTotal;
          if (now >= nextReport || (transferring && nextReport - now > 1000)) {
            report(peers.isEmpty() ? "Waiting for other devices" : "Connected to group");
            nextReport = now + (transferring ? 750 : 3000);
          }
          byte[] packet = inbox.poll(outbox.isEmpty() && !changed ? 180 : 5, TimeUnit.MILLISECONDS);
          for (int i = 0; packet != null && i < 64; i++) {
            space.release(packet.length);
            handle(packet);
            packet = i < 63 ? inbox.poll() : null;
          }
        }
      } catch (Index.FolderLost e) {
        // Se atiende abajo, ya sin conexión.
        System.err.println(e.getMessage());
      } catch (SecurityException e) {
        report("Authorization denied");
        throw e;
      } catch (CompletionException
          | java.net.http.HttpTimeoutException
          | UnknownHostException
          | java.net.SocketException e) {
        System.err.println("Connection lost. Retrying.");
      } catch (IOException e) {
        // Muchos errores son consecuencia de que la carpeta ya no está.
        if (lost()) System.err.println("The synced folder disappeared: " + e.getMessage());
        else if (e instanceof FileSystemException
            || Files.exists(index.journal)
            || e.getMessage() != null
                && e.getMessage()
                    .matches(
                        ".*(MiB|Symbolic|collision|special"
                            + " file|Uppercase|corrupt).*")) {
          report("Stopped: check folder and disk space");
          throw e;
        }
        else System.err.println("I/O error: " + e.getMessage());
      } finally {
        if (socket != null) {
          socket.abort();
          socket = null;
        }
        peers.clear();
        outbox.clear();
        uploads.clear();
        down.reset();
        up.reset();
        upDone = upTotal = 0;
        upFraction = 0;
        pending.clear();
        active.clear();
        take();
        while (!inbox.isEmpty()) take();
      }
      if (lost()) reopen();
      if (paused || stopped) {
        delay = 1;
        continue;
      }
      report("Disconnected");
      // Sincronizar ahora salta la espera del reintento.
      delay = nap(delay * 1000L) ? 1 : Math.min(delay * 2, 30);
    }
  }

  private boolean lost() {
    try {
      index.validateRoot();
      return false;
    } catch (Index.FolderLost e) {
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  /** Empieza de cero con la carpeta. Si aún no se puede recrear, se intenta en la siguiente vuelta. */
  private void reopen() {
    try {
      // Mientras se vigila, Windows no termina de borrar la carpeta.
      index.watcher.close();
      var fresh = new Index(profile);
      index = fresh;
      oversized.clear();
      mismatches.clear();
      counted = -1;
    } catch (Exception e) {
      System.err.println("Could not recreate the synced folder: " + e.getMessage());
    }
  }

  private long nextActivity;
  private CompletableFuture<?> reporting;

  /** Cuenta al servidor, por tandas y sin esperar la respuesta, lo que se hizo en este equipo. */
  private void report(long now) throws IOException {
    for (Integer n; (n = sent.poll()) != null; )
      for (int i = 0; i < n && !index.activity.isEmpty(); i++) index.activity.removeFirst();
    if (now < nextActivity || reporting != null && !reporting.isDone() || index.activity.isEmpty())
      return;
    nextActivity = now + 2000;
    var batch = index.activity.stream().limit(100).toList();
    var req =
        request(profile, "/v1/me/activity")
            .header("Authorization", "Bearer " + profile.token())
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(batch)))
            .build();
    reporting =
        HTTP.sendAsync(req, HttpResponse.BodyHandlers.discarding())
            .thenAccept(
                response -> {
                  // Si falla por la red se reintenta. La cola solo la toca el hilo del agente.
                  if (response.statusCode() == 200) sent.add(batch.size());
                });
  }

  private final Queue<Integer> sent = new ConcurrentLinkedQueue<>();

  private void scan() throws Exception {
    changed = false;
    changed = index.scan();
    lastScan = System.currentTimeMillis();
    fullScan = lastScan + checkSeconds * 1000L;
  }

  private void take() {
    byte[] packet = inbox.poll();
    if (packet != null) space.release(packet.length);
  }

  /**
   * Comparar índices es una reparación, para cuando las cosas se calman. En plena carga todos
   * difieren de todos, y compararse entre veinte equipos ahogaba la sincronización.
   */
  private boolean quiet() {
    return outbox.isEmpty() && System.currentTimeMillis() - lastNews > 10_000;
  }

  /** Envía una tanda corta de anuncios, para que las descargas no esperen a que salga toda la lista. */
  private void flush() throws Exception {
    for (var queue = outbox.entrySet().iterator(); queue.hasNext(); ) {
      var item = queue.next();
      if (!peers.containsKey(item.getKey())) {
        queue.remove();
        continue;
      }
      var paths = item.getValue().iterator();
      for (int i = 0; i < 32 && paths.hasNext(); i++) {
        var e = index.entries.get(paths.next());
        paths.remove();
        if (e != null)
          // Las carpetas usan otro tipo de mensaje: las versiones anteriores del cliente lo ignoran.
          send(
              item.getKey(),
              new Header(Index.isFolder(e.path()) ? "folder" : "offer", e, null),
              new byte[0]);
      }
      if (item.getValue().isEmpty()) queue.remove();
    }
  }

  /**
   * Si con los mismos índices ya se intercambió todo y siguen sin coincidir, repetirlo enseguida no
   * cambia nada: la espera se duplica hasta cinco minutos.
   */
  private boolean worthExchanging(String peer, String theirs) {
    String digests = theirs + index.summary();
    var last = mismatches.get(peer);
    long now = System.currentTimeMillis();
    boolean same = last != null && last.digests.equals(digests);
    if (same && now < last.next) return false;
    long delay = same ? Math.min(last.delay * 2, 300_000) : 15_000;
    mismatches.put(peer, new Mismatch(digests, now + delay - 1000, delay));
    return true;
  }

  /** Sin nada que enviar ni recibir y sin novedades en los últimos segundos. */
  private boolean settled(long now) {
    return pending.isEmpty() && active.isEmpty() && outbox.isEmpty() && now - lastNews > 2500;
  }

  private boolean hasIssues() {
    return !index.warnings.isEmpty() || !index.blocked.isEmpty()
        || !index.problems.isEmpty() || !oversized.isEmpty();
  }

  /**
   * "Al día" solo se afirma cuando cada equipo conectado confirma que tiene la misma lista y
   * nada pendiente. Mientras tanto la ventana dice que está comprobando.
   */
  private void verifySync(long now) throws Exception {
    if (hasIssues()) {
      verifySent = false;
      inSync = false;
      syncNote = "Some items could not be synced.";
      return;
    }
    if (peers.isEmpty() || !settled(now)) {
      verifySent = false;
      inSync = false;
      syncNote = "";
      return;
    }
    // Lo que el índice da por recibido tiene que estar de verdad en el disco.
    if (now - missingChecked >= (inSync ? 30_000 : 1000)) {
      missingChecked = now;
      missingFiles = index.missingOnDisk();
    }
    if (missingFiles > 0) {
      verifySent = false;
      inSync = false;
      syncNote = missingFiles + (missingFiles == 1 ? " item" : " items") + " not downloaded yet.";
      if (now >= missingRetry) {
        // Se vuelve a pedir la lista completa a todos los equipos.
        missingRetry = now + 15_000;
        mismatches.clear();
        nextExchange = 0;
        nextFull = 0;
        nextPeers = 0;
      }
      return;
    }
    if (!verifySent) {
      verifySent = true;
      verifyAt = now;
      verified.clear();
      syncNote = "";
      for (String peer : peers.keySet())
        send(peer, new Header("verify", null, index.summary()), new byte[0]);
      inSync = false;
      return;
    }
    // Quien tenía algo por confirmar y ya terminó, contesta ahora.
    for (var it = owed.entrySet().iterator(); it.hasNext(); ) {
      var e = it.next();
      if (!peers.containsKey(e.getKey())) it.remove();
      else if (e.getValue().equals(index.summary())) {
        send(e.getKey(), new Header("verified", null, e.getValue()), new byte[0]);
        it.remove();
      } else it.remove();
    }
    verified.keySet().retainAll(peers.keySet());
    int missing = 0;
    for (String peer : peers.keySet()) if (!verified.containsKey(peer)) missing++;
    if (missing == 0) {
      inSync = true;
      int n = peers.size();
      syncNote = "Checked with " + n + (n == 1 ? " device." : " devices.");
    } else if (now - verifyAt > 12_000) {
      inSync = false;
      syncNote =
          missing == 1
              ? "Could not confirm with 1 device."
              : "Could not confirm with " + missing + " devices.";
      // Se vuelve a intentar de vez en cuando.
      if (now - verifyAt > 30_000) verifySent = false;
    }
  }

  void announce(String peer, Collection<Index.Entry> entries) throws Exception {
    // Primero los borrados, con el contenido antes que su carpeta. Después las carpetas nuevas, de
    // fuera hacia dentro, y al final los archivos.
    Comparator<Index.Entry> byPath = Comparator.comparing(Index.Entry::path);
    Predicate<Index.Entry> deleted = e -> Index.main(e) == null;
    Predicate<Index.Entry> folder = e -> Index.isFolder(e.path());
    var ordered =
        Stream.of(
                entries.stream().filter(deleted).sorted(byPath.reversed()),
                entries.stream().filter(deleted.negate().and(folder)).sorted(byPath),
                entries.stream().filter(deleted.negate().and(folder.negate())).sorted(byPath))
            .flatMap(s -> s)
            .toList();
    if (ordered.isEmpty()) return;
    var queue = outbox.computeIfAbsent(peer, k -> new LinkedHashSet<>());
    for (var e : ordered) queue.add(e.path());
  }

  void send(String peer, Header head, byte[] data) throws Exception {
    byte[] meta = JSON.writeValueAsBytes(head);
    if (meta.length > 48000) throw new IOException("Index too large");
    byte[] plain =
        ByteBuffer.allocate(4 + meta.length + data.length)
            .putInt(meta.length)
            .put(meta)
            .put(data)
            .array();
    var cipher = Cipher.getInstance("AES/GCM/NoPadding");
    byte[] nonce = random(12);
    cipher.init(Cipher.ENCRYPT_MODE, peers.get(peer).out, new GCMParameterSpec(128, nonce));
    byte[] secret = cipher.doFinal(plain);
    var packet =
        ByteBuffer.allocate(76 + secret.length)
            .put(peer.getBytes(StandardCharsets.US_ASCII))
            .put(nonce)
            .put(secret)
            .flip();
    socket.sendBinary(packet, true).orTimeout(12, TimeUnit.SECONDS).join();
  }

  void handle(byte[] frame) throws Exception {
    if (frame.length < 96) return;
    String peer = new String(frame, 0, 64, StandardCharsets.US_ASCII);
    Keys keys = peers.get(peer);
    if (keys == null) return;
    var cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.DECRYPT_MODE, keys.in, new GCMParameterSpec(128, frame, 64, 12));
    ByteBuffer packet;
    try {
      packet = ByteBuffer.wrap(cipher.doFinal(frame, 76, frame.length - 76));
    } catch (AEADBadTagException ex) {
      return;
    }
    int n = packet.getInt();
    if (n < 1 || n > 48000 || n > packet.remaining()) return;
    var meta = new byte[n];
    packet.get(meta);
    Header h;
    try {
      h = JSON.readValue(meta, Header.class);
    } catch (tools.jackson.core.JacksonException e) {
      return;
    }
    if (h != null && "verified".equals(h.kind)) {
      if (h.digest != null && h.digest.equals(index.summary())) verified.put(peer, System.currentTimeMillis());
      return;
    }
    if (h != null && "verify".equals(h.kind)) {
      if (index.summary().equals(h.digest)) {
        // Misma lista. Solo se confirma cuando este equipo tampoco tiene nada pendiente.
        if (!hasIssues() && settled(System.currentTimeMillis())) send(peer, new Header("verified", null, h.digest), new byte[0]);
        else owed.put(peer, h.digest);
      } else if (System.currentTimeMillis() >= nextExchange
          && !index.summary().equals(h.digest)
          && worthExchanging(peer, h.digest)) {
        nextExchange = System.currentTimeMillis() + 3000;
        announce(peer, index.entries.values());
        send(peer, new Header("fetch", null, index.summary()), new byte[0]);
      }
      return;
    }
    if (h != null && "summary".equals(h.kind)) {
      if (quiet()
          && System.currentTimeMillis() >= nextExchange
          && !index.summary().equals(h.digest)
          && worthExchanging(peer, h.digest)) {
        nextExchange = System.currentTimeMillis() + 3000;
        announce(peer, index.entries.values());
        send(peer, new Header("fetch", null, index.summary()), new byte[0]);
      }
      return;
    }
    if (h != null && "fetch".equals(h.kind)) {
      if (!index.summary().equals(h.digest)) announce(peer, index.entries.values());
      return;
    }
    if (h == null
        || h.kind == null
        || h.entry == null
        || h.entry.path() == null
        || h.entry.heads() == null) return;
    var entry = h.entry;
    switch (h.kind) {
      case "offer", "folder" -> accept(peer, entry);
      case "get" -> {
        lastNews = System.currentTimeMillis();
        var local = index.entries.get(entry.path());
        if (local != null
            && h.digest != null
            && index.content.contains(h.digest)
            && local.heads().stream()
                .anyMatch(v -> v.sha256().filter(h.digest::equals).isPresent())) {
          var block = index.content.read(h.digest, h.offset);
          // Un objeto de un solo bloque se comprueba gratis. Si un corte de luz lo dañó, se
          // descarta y se vuelve a crear en el siguiente escaneo.
          if (block != null
              && block.offset() == 0
              && block.data().length == block.size()
              && !block.checksum().equals(h.digest)) {
            index.content.discard(h.digest);
            index.stamps.remove(entry.path());
            block = null;
          }
          if (block != null) {
            send(
                peer,
                new Header("data", local, h.digest, block.offset(), block.size(), block.checksum()),
                block.data());
            txBytes += block.data().length;
            uploads.sent(
                new Request(peer, entry.path(), h.digest),
                block.offset() + block.data().length,
                block.size(),
                System.currentTimeMillis());
          } else send(peer, new Header("gone", entry, h.digest), new byte[0]);
        } else send(peer, new Header("gone", entry, h.digest), new byte[0]);
      }
      case "gone" -> {
        var r = new Request(peer, entry.path(), h.digest);
        active.remove(r);
        pending.remove(r);
        pump();
      }
      case "data" -> receiveBlock(peer, h, packet);
    }
  }

  void receiveBlock(String peer, Header h, ByteBuffer packet) throws Exception {
    var r = new Request(peer, h.entry.path(), h.digest);
    Transfer t = active.get(r);
    if (t == null || h.offset != t.download.offset() || packet.remaining() > ContentStore.BLOCK)
      return;
    if (h.size > FILE_LIMIT) {
      oversized.put(r.path, r.digest);
      active.remove(r);
      pending.remove(r);
      System.err.println("Skipped by local size limit: " + r.path);
      pump();
      return;
    }
    byte[] data = new byte[packet.remaining()];
    packet.get(data);
    rxBytes += data.length;
    var block = new ContentStore.Block(h.size, h.offset, data, h.checksum);
    boolean done = t.download.accept(block);
    t.lastProgress = System.nanoTime();
    t.window.received(t.lastProgress);
    blocksReceived++;
    lastNews = System.currentTimeMillis();
    if (done) {
      active.remove(r);
      pending.remove(r);
      completed++;
      System.out.println("Received: " + r.path + " (" + h.size + " bytes)");
      accept(peer, t.entry);
    }
    pump();
  }

  // The ordered WebSocket keeps the receive buffer bounded to one block per frame.
  private void requestWindow(Request r, Transfer t, int blocks) throws Exception {
    long end =
        t.download.total() < 0
            ? t.download.offset() + 1
            : Math.min(
                t.download.total(), t.download.offset() + (long) blocks * ContentStore.BLOCK);
    while (t.requested < end && outstanding() < MAX_OUTSTANDING) {
      t.window.requested(System.nanoTime());
      send(r.peer, new Header("get", t.entry, r.digest, t.requested, 0, null), new byte[0]);
      t.requested += ContentStore.BLOCK;
    }
  }

  private int outstanding() {
    long blocks = 0;
    for (var t : active.values())
      blocks += (t.requested - t.download.offset() + ContentStore.BLOCK - 1) / ContentStore.BLOCK;
    return (int) blocks;
  }

  /** Recalcula el avance que ve la ventana. Es barato: como mucho hay MAX_ACTIVE descargas. */
  private void progress(long now) {
    leftFiles = pending.size();
    double partial = 0;
    for (var t : active.values())
      if (t.download.total() > 0) partial += (double) t.download.offset() / t.download.total();
    int total = completed + leftFiles;
    // La barra solo avanza: si aparecen más archivos mientras tanto, espera en vez de retroceder.
    double now100 = total == 0 ? 0 : Math.min(1, (completed + partial) / total);
    if (downPeak >= 1 && leftFiles > 0) downPeak = now100;
    downPeak = Math.max(downPeak, now100);
    fraction = total == 0 ? 1 : downPeak;
    doneFiles = completed;
    // La tanda termina cuando no queda nada y pasan unos segundos sin novedades.
    if (leftFiles == 0 && completed > 0 && now - lastNews > 2500) {
      completed = 0;
      doneFiles = 0;
      downPeak = 0;
      finishedAt = now;
    }
    uploads.expire(now);
    upDone = uploads.finished;
    upTotal = uploads.total();
    upFraction = uploads.fraction();
    long remaining = 0;
    for (var t : active.values()) {
      if (t.download.total() < 0) {
        remaining = -1;
        break;
      }
      remaining += t.download.total() - t.download.offset();
    }
    long tick = System.nanoTime();
    down.sample(tick, rxBytes, leftFiles == active.size() ? remaining : -1);
    up.sample(tick, txBytes, uploads.remaining());
  }

  void pump() throws Exception {
    while (active.size() < MAX_ACTIVE) {
      var next =
          pending.keySet().stream()
              .filter(r -> active.keySet().stream().noneMatch(x -> x.digest.equals(r.digest)))
              .findFirst();
      if (next.isEmpty()) break;
      var r = next.get();
      var e = pending.get(r);
      if (e == null) continue;
      if (index.content.contains(r.digest)) {
        pending.remove(r);
        completed++;
        receive(e);
        continue;
      }
      if (index.content.partialAboveLimit(r.digest)) {
        oversized.put(r.path, r.digest);
        pending.remove(r);
        continue;
      }
      var part = index.content.new Download(r.digest);
      if (part.offset() > 0) {
        resumedBytes += part.offset();
        System.out.println("Resuming " + r.path + " from byte " + part.offset());
      }
      var t = new Transfer(e, part);
      active.put(r, t);
    }
    // Give each idle transfer a slot before filling the larger windows.
    for (var item : active.entrySet())
      requestWindow(item.getKey(), item.getValue(), 1);
    for (var item : active.entrySet()) {
      var t = item.getValue();
      requestWindow(item.getKey(), t, t.window.blocks(active.size()));
    }
  }

  /** Una entrada que falla se anota y se reintenta: no corta la conexión ni detiene a las demás. */
  private Set<String> receive(Index.Entry entry) throws Exception {
    try {
      var needed = index.receive(entry);
      index.problems.remove(entry.path());
      return needed;
    } catch (IOException e) {
      index.checkRoot();
      if (Files.exists(index.journal)) throw e;
      index.fail(entry.path(), e);
      return Set.of();
    }
  }

  void accept(String peer, Index.Entry entry) throws Exception {
    var blocked = oversized.get(entry.path());
    if (blocked != null) {
      if (entry.heads().stream().anyMatch(v -> v.sha256().filter(blocked::equals).isPresent()))
        return;
      oversized.remove(entry.path());
    }
    long before = index.revision;
    var needed = receive(entry);
    if (index.revision != before
        || needed.stream().anyMatch(d -> !pending.containsKey(new Request(peer, entry.path(), d))))
      lastNews = System.currentTimeMillis();
    // A new version advertised by the same peer supersedes the old transfer.
    pending
        .keySet()
        .removeIf(
            k -> k.peer.equals(peer) && k.path.equals(entry.path()) && !needed.contains(k.digest));
    active.keySet().retainAll(pending.keySet());
    for (String digest : needed) {
      Request r = new Request(peer, entry.path(), digest);
      if (pending.size() < 20_000) pending.putIfAbsent(r, entry);
    }
    pump();
  }
}
