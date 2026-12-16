package sync;

import static sync.Client.*;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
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

  static final int WINDOW = 4;
  static final int MAX_ACTIVE = 2;

  static final class Transfer {
    final Index.Entry entry;
    final ContentStore.Download download;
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
  final Index index;
  final String self;
  final Map<String, Keys> peers = new HashMap<>();
  final Map<Request, Index.Entry> pending = new LinkedHashMap<>();
  final Map<Request, Transfer> active = new LinkedHashMap<>();
  final Map<String, String> oversized = new TreeMap<>();
  long blocksReceived, resumedBytes;
  final BlockingQueue<byte[]> inbox = new ArrayBlockingQueue<>(12);
  WebSocket socket;
  long nextStats, nextScan, fullScan, nextPeers, nextFull, nextReport, nextPing;
  volatile String state = "";
  /** Controles manuales, usados por el icono de bandeja y por el panel local. */
  volatile boolean paused, syncNow;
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
          inbox.put(chunks.toByteArray());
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
    busy = pending.size() + active.size();
    if (!status.equals(state)) {
      System.out.println(status);
      state = status;
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("reclaimedBytes", reclaimed);
    m.put("time", Instant.now().toString());
    m.put("state", status);
    m.put("onlinePeers", peers.size());
    m.put("files", index.entries.values().stream().filter(e -> Index.main(e) != null).count());
    m.put("pendingRequests", pending.size());
    m.put("maxFileMiB", FILE_LIMIT / ContentStore.MIB);
    m.put("skippedLocal", index.warnings);
    m.put("skippedRemote", oversized.keySet());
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
    m.put(
        "conflicts",
        index.entries.values().stream()
            .filter(
                e -> {
                  var v = SyncCore.view(e.heads());
                  return v.deleteConflict() || !v.copies().isEmpty();
                })
            .map(Index.Entry::path)
            .toList());
    save(HOME.resolve("status.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(m));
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
  private long reclaimed;
  private Retention previous;

  void maintain(long now) {
    var policy = retention;
    if (now < nextCleanup && policy.equals(previous)) return;
    previous = policy;
    nextCleanup = now + TimeUnit.MINUTES.toMillis(policy.intervalMinutes());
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
          nap(500);
          continue;
        }
        var config = me(profile);
        if (!config.approved()) {
          report("Pending approval");
          nap(3000);
          continue;
        }
        index.scan(true);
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
            // Sincronizar ahora: escaneo completo, resumen a los pares y revisión de pares.
            syncNow = false;
            nextScan = 0;
            fullScan = 0;
            nextFull = 0;
            nextPeers = 0;
            nextReport = 0;
          }
          if (index.events()) nextScan = Math.min(nextScan, now + 500);
          if (now >= nextScan) {
            index.scan(now >= fullScan);
            if (now >= fullScan) fullScan = now + checkSeconds * 1000L;
            nextScan = now + 5000;
          }
          boolean all = now >= nextFull;
          if (now >= nextPeers) {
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
          if (all || !index.dirty.isEmpty()) {
            if (all) {
              nextFull = now + 15000;
            }
            for (String peer : peers.keySet()) {
              if (all) send(peer, new Header("summary", null, index.summary()), new byte[0]);
              if (!index.dirty.isEmpty())
                announce(peer, index.dirty.stream().map(index.entries::get).toList());
            }
            index.dirty.clear();
          }
          if (now >= nextReport) {
            report(peers.isEmpty() ? "Waiting for other devices" : "Connected to group");
            nextReport = now + 3000;
          }
          byte[] packet = inbox.poll(180, TimeUnit.MILLISECONDS);
          if (packet != null) handle(packet);
        }
      } catch (SecurityException e) {
        report("Authorization denied");
        throw e;
      } catch (CompletionException
          | java.net.http.HttpTimeoutException
          | UnknownHostException
          | java.net.SocketException e) {
        System.err.println("Connection lost. Retrying.");
      } catch (IOException e) {
        if (e instanceof FileSystemException
            || Files.exists(index.journal)
            || e.getMessage() != null
                && e.getMessage()
                    .matches(
                        ".*(marker|MiB|Symbolic|collision|special"
                            + " file|Uppercase|corrupt).*")) {
          report("Stopped: check folder and disk space");
          throw e;
        }
        System.err.println("I/O error: " + e.getMessage());
      } finally {
        if (socket != null) {
          socket.abort();
          socket = null;
        }
        peers.clear();
        pending.clear();
        active.clear();
        inbox.clear();
      }
      if (paused || stopped) {
        delay = 1;
        continue;
      }
      report("Disconnected");
      // Sincronizar ahora salta la espera del reintento.
      delay = nap(delay * 1000L) ? 1 : Math.min(delay * 2, 30);
    }
  }

  void announce(String peer, Collection<Index.Entry> entries) throws Exception {
    for (var e : entries) send(peer, new Header("offer", e, null), new byte[0]);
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
    } catch (IOException e) {
      return;
    }
    if (h != null && "summary".equals(h.kind)) {
      if (!index.summary().equals(h.digest)) {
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
      case "offer" -> accept(peer, entry);
      case "get" -> {
        var local = index.entries.get(entry.path());
        if (local != null
            && h.digest != null
            && local.heads().stream()
                .anyMatch(v -> v.sha256().filter(h.digest::equals).isPresent())) {
          var block = index.content.read(h.digest, h.offset);
          if (block != null)
            send(
                peer,
                new Header("data", local, h.digest, block.offset(), block.size(), block.checksum()),
                block.data());
          else send(peer, new Header("gone", entry, h.digest), new byte[0]);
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
    var block = new ContentStore.Block(h.size, h.offset, data, h.checksum);
    boolean done = t.download.accept(block);
    t.lastProgress = System.nanoTime();
    blocksReceived++;
    if (done) {
      active.remove(r);
      pending.remove(r);
      System.out.println("Received: " + r.path + " (" + h.size + " bytes)");
      accept(peer, t.entry);
    } else requestWindow(r, t);
    pump();
  }

  // The ordered WebSocket keeps the receive buffer bounded to one block per frame.
  void requestWindow(Request r, Transfer t) throws Exception {
    long end =
        t.download.total() < 0
            ? t.download.offset() + 1
            : Math.min(
                t.download.total(), t.download.offset() + (long) WINDOW * ContentStore.BLOCK);
    while (t.requested < end) {
      send(r.peer, new Header("get", t.entry, r.digest, t.requested, 0, null), new byte[0]);
      t.requested += ContentStore.BLOCK;
    }
  }

  void pump() throws Exception {
    if (active.size() >= MAX_ACTIVE) return;
    for (var r : List.copyOf(pending.keySet())) {
      if (active.size() >= MAX_ACTIVE) return;
      if (active.keySet().stream().anyMatch(x -> x.digest.equals(r.digest))) continue;
      var e = pending.get(r);
      if (e == null) continue;
      if (index.content.contains(r.digest)) {
        pending.remove(r);
        index.receive(e);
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
      requestWindow(r, t);
    }
  }

  void accept(String peer, Index.Entry entry) throws Exception {
    var blocked = oversized.get(entry.path());
    if (blocked != null) {
      if (entry.heads().stream().anyMatch(v -> v.sha256().filter(blocked::equals).isPresent()))
        return;
      oversized.remove(entry.path());
    }
    var needed = index.receive(entry);
    // A new version advertised by the same peer supersedes the old transfer.
    pending
        .keySet()
        .removeIf(
            k -> k.peer.equals(peer) && k.path.equals(entry.path()) && !needed.contains(k.digest));
    active.keySet().retainAll(pending.keySet());
    for (String digest : needed) {
      Request r = new Request(peer, entry.path(), digest);
      if (pending.size() < 1024) pending.putIfAbsent(r, entry);
    }
    pump();
  }
}
