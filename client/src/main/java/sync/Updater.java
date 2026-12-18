package sync;

import static java.nio.file.StandardCopyOption.*;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleConsumer;
import java.util.jar.JarFile;
import tools.jackson.databind.JsonNode;

/**
 * Actualiza el cliente desde las versiones publicadas en GitHub. Se descarga el jar nuevo, se
 * comprueba su SHA-256 y su versión, y un proceso auxiliar lo pone en el sitio del actual y abre el
 * programa otra vez cuando este se ha cerrado.
 */
final class Updater {
  private static final String REPO =
      System.getenv().getOrDefault("SYNC_UPDATE_REPO", "jrsaavedra1022/team-sync");
  private static final String API =
      System.getenv().getOrDefault("SYNC_UPDATE_API", "https://api.github.com");
  private static final long MAX_JAR = 200L * 1024 * 1024;
  private static final HttpClient HTTP =
      HttpClient.newBuilder()
          .followRedirects(HttpClient.Redirect.NORMAL)
          .connectTimeout(Duration.ofSeconds(15))
          .build();

  /** Argumentos con los que se arrancó, para abrir el programa igual tras actualizar. */
  static volatile String[] launchArgs = new String[0];

  record Release(String version, String notes, String jarUrl, String sumsUrl) {}

  private Updater() {}

  /** El jar desde el que corre este programa, o null si se ejecuta desde clases sueltas. */
  static Path runningJar() {
    try {
      var path = Path.of(System.getProperty("java.class.path").split(java.io.File.pathSeparator)[0]);
      return path.toString().endsWith(".jar") && Files.isRegularFile(path)
          ? path.toAbsolutePath()
          : null;
    } catch (RuntimeException e) {
      return null;
    }
  }

  static String versionOf(Path jar) {
    try (var file = new JarFile(jar.toFile())) {
      var v = file.getManifest().getMainAttributes().getValue("Implementation-Version");
      return v == null ? "" : v;
    } catch (IOException | RuntimeException e) {
      return "";
    }
  }

  static String current() {
    var jar = runningJar();
    var v = jar == null ? "" : versionOf(jar);
    return v.isEmpty() ? "dev" : v;
  }

  /** Se puede actualizar solo si el programa corre desde un jar y su versión es conocida. */
  static boolean supported() {
    return runningJar() != null && !current().equals("dev");
  }

  static boolean newer(String candidate, String installed) {
    var a = parts(candidate);
    var b = parts(installed);
    for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
      int x = i < a.size() ? a.get(i) : 0, y = i < b.size() ? b.get(i) : 0;
      if (x != y) return x > y;
    }
    return false;
  }

  private static List<Integer> parts(String version) {
    var result = new ArrayList<Integer>();
    for (var piece : version.replaceFirst("^v", "").split("[.\\-+]")) {
      try {
        result.add(Integer.parseInt(piece));
      } catch (NumberFormatException e) {
        break;
      }
    }
    return result;
  }

  private static boolean trusted(String url) {
    try {
      var uri = URI.create(url);
      var apiHost = URI.create(API).getHost();
      boolean local = Set.of("localhost", "127.0.0.1").contains(uri.getHost());
      boolean official = "https".equals(uri.getScheme()) && "github.com".equals(uri.getHost());
      boolean custom = uri.getHost() != null && uri.getHost().equals(apiHost);
      return official || (custom && ("https".equals(uri.getScheme()) || local));
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** La última versión publicada, o null si no hay ninguna. */
  static Release latest() throws IOException, InterruptedException {
    var request =
        HttpRequest.newBuilder(URI.create(API + "/repos/" + REPO + "/releases/latest"))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "team-sync-client")
            .timeout(Duration.ofSeconds(20))
            .build();
    var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() == 404) return null;
    if (response.statusCode() != 200)
      throw new IOException("GitHub answered " + response.statusCode());
    JsonNode json = Client.JSON.readTree(response.body());
    String tag = json.path("tag_name").asString("");
    String jar = null, sums = null;
    for (var asset : json.path("assets")) {
      String name = asset.path("name").asString(""), url = asset.path("browser_download_url").asString("");
      if (name.equals("team-sync.jar")) jar = url;
      if (name.equals("SHA256SUMS")) sums = url;
    }
    if (tag.isEmpty() || jar == null || sums == null || !trusted(jar) || !trusted(sums))
      throw new IOException("The latest release has no verifiable client");
    return new Release(tag.replaceFirst("^v", ""), json.path("body").asString(""), jar, sums);
  }

  private static InputStream open(String url) throws IOException, InterruptedException {
    return get(url).body();
  }

  private static HttpResponse<InputStream> get(String url) throws IOException, InterruptedException {
    var request =
        HttpRequest.newBuilder(URI.create(url))
            .header("User-Agent", "team-sync-client")
            .timeout(Duration.ofMinutes(10))
            .build();
    var response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
    if (response.statusCode() != 200) {
      response.body().close();
      throw new IOException("The download failed (" + response.statusCode() + ")");
    }
    return response;
  }

  /** Descarga el jar nuevo y lo deja comprobado. {@code progress} recibe de 0 a 1. */
  static Path download(Release release, DoubleConsumer progress)
      throws IOException, InterruptedException {
    String expected = null;
    try (var in = open(release.sumsUrl)) {
      for (var line : new String(in.readNBytes(64 * 1024), java.nio.charset.StandardCharsets.UTF_8).split("\\R")) {
        var cut = line.trim().split("\\s+", 2);
        if (cut.length == 2 && cut[1].replaceFirst("^\\*", "").equals("team-sync.jar"))
          expected = cut[0].toLowerCase(Locale.ROOT);
      }
    }
    if (expected == null || !expected.matches("[0-9a-f]{64}"))
      throw new IOException("The release has no checksum for the client");

    var dir = Files.createDirectories(Client.HOME.resolve("updates"));
    var target = dir.resolve("team-sync-" + release.version + ".jar");
    var temp = dir.resolve("team-sync-" + release.version + ".part");
    var md = ContentStore.sha();
    long total = 0;
    var response = get(release.jarUrl);
    // Con el tamaño real el porcentaje sube parejo; si no lo da el servidor, se calcula a ojo.
    long expectedSize = response.headers().firstValueAsLong("Content-Length").orElse(14_000_000L);
    try (var in = response.body();
        var out = Files.newOutputStream(temp)) {
      byte[] buffer = new byte[64 * 1024];
      for (int n; (n = in.read(buffer)) != -1; ) {
        total += n;
        if (total > MAX_JAR) throw new IOException("The download is too large");
        md.update(buffer, 0, n);
        out.write(buffer, 0, n);
        progress.accept(Math.min(0.99, (double) total / Math.max(1, expectedSize)));
      }
    } catch (IOException | RuntimeException e) {
      Files.deleteIfExists(temp);
      throw e;
    }
    if (!HexFormat.of().formatHex(md.digest()).equals(expected)) {
      Files.deleteIfExists(temp);
      throw new IOException("The download is corrupted (SHA-256 does not match)");
    }
    if (!versionOf(temp).equals(release.version)) {
      Files.deleteIfExists(temp);
      throw new IOException("The downloaded file is not version " + release.version);
    }
    Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING);
    progress.accept(1);
    return target;
  }

  /**
   * Lanza el proceso auxiliar y devuelve. Quien llama debe cerrar el programa enseguida: el auxiliar
   * espera a que este proceso termine antes de tocar el jar.
   */
  static void restartInto(Path newJar, boolean relaunch) throws IOException {
    var current = runningJar();
    if (current == null) throw new IOException("Updates only work from the team-sync.jar file");
    String java =
        ProcessHandle.current().info().command().orElse(
            Path.of(System.getProperty("java.home"), "bin", "java").toString());
    // El auxiliar corre desde una copia de ESTA versión, no de la nueva: si la nueva estuviera
    // rota, aun así puede deshacer el cambio. Tampoco puede ser el propio jar, que va a cambiar.
    var helper = Files.createDirectories(Client.HOME.resolve("updates")).resolve("updater.jar");
    Files.copy(current, helper, REPLACE_EXISTING);
    var command = new ArrayList<String>();
    command.add(java);
    command.add("-jar");
    command.add(helper.toString());
    command.add("apply-update");
    command.add(Long.toString(ProcessHandle.current().pid()));
    command.add(current.toString());
    command.add(newJar.toString());
    command.add(relaunch ? "relaunch" : "stay");
    command.addAll(List.of(launchArgs));
    var log = Client.HOME.resolve("update.log").toFile();
    new ProcessBuilder(command)
        .redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        .start();
  }

  /** El proceso auxiliar: cambia el jar y abre el programa. Corre desde el jar nuevo. */
  static void apply(String[] args) throws Exception {
    Files.createDirectories(Client.HOME);
    long pid = Long.parseLong(args[1]);
    var target = Path.of(args[2]);
    var fresh = Path.of(args[3]);
    boolean relaunch = args[4].equals("relaunch");
    var launch = new ArrayList<String>(List.of(args).subList(5, args.length));
    log("Waiting for process " + pid);
    ProcessHandle.of(pid)
        .ifPresent(
            h -> {
              try {
                h.onExit().get(90, TimeUnit.SECONDS);
              } catch (Exception e) {
                log("The old process did not close: " + e);
              }
            });

    var backup = target.resolveSibling(target.getFileName() + ".old");
    boolean replaced = false;
    for (int attempt = 0; attempt < 40 && !replaced; attempt++) {
      try {
        Files.copy(target, backup, REPLACE_EXISTING);
        var staged = target.resolveSibling(".sync-tmp-update.jar");
        Files.copy(fresh, staged, REPLACE_EXISTING);
        Files.move(staged, target, ATOMIC_MOVE, REPLACE_EXISTING);
        replaced = true;
      } catch (IOException e) {
        // Windows suelta el jar unos instantes después de cerrar el programa.
        log("Waiting to replace the jar: " + e);
        Thread.sleep(500);
      }
    }
    var run = replaced ? target : fresh;
    log(replaced ? "Updated " + target : "Could not replace " + target + ", using " + fresh);
    if (replaced) Files.deleteIfExists(fresh);
    if (!relaunch) return;

    // El programa nuevo ve esta marca, la borra y abre su ventana para que se note que volvió.
    Files.writeString(Client.HOME.resolve("opened-after-update"), "1");
    var p = start(run, launch);
    boolean tray = launch.isEmpty() || launch.get(0).equals("tray") || launch.get(0).equals("web");
    // Un programa de bandeja que se cierra enseguida es que la versión nueva no arranca.
    if (tray && p.waitFor(10, TimeUnit.SECONDS) && replaced && Files.exists(backup)) {
      log("The new version did not start. Going back to the previous one.");
      Files.copy(backup, target, REPLACE_EXISTING);
      start(target, launch);
    }
  }

  private static Process start(Path jar, List<String> args) throws IOException {
    String java =
        ProcessHandle.current().info().command().orElse(
            Path.of(System.getProperty("java.home"), "bin", "java").toString());
    var command = new ArrayList<String>(List.of(java, "-jar", jar.toString()));
    command.addAll(args);
    Files.createDirectories(Client.HOME);
    return new ProcessBuilder(command)
        .redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.appendTo(Client.HOME.resolve("update.log").toFile()))
        .start();
  }

  private static void log(String line) {
    System.out.println(java.time.Instant.now() + " " + line);
  }
}
