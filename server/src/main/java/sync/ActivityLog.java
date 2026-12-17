package sync;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Registro de actividad por la salida estándar, una línea JSON por acción, para recogerlo con Loki y
 * verlo en Grafana. Desactivado salvo con SYNC_ACTIVITY_LOG=true, porque obliga a los clientes a
 * contarle al servidor los nombres de los archivos. El contenido nunca sale de los equipos.
 *
 * <p>Las peticiones solo dejan las líneas en una cola: escribe un único hilo aparte. Si la salida se
 * atasca, se descartan líneas en vez de frenar el servidor.
 */
final class ActivityLog {
  static final boolean ENABLED = "true".equalsIgnoreCase(System.getenv("SYNC_ACTIVITY_LOG"));
  static final int MAX_BATCH = 100;

  /** Lo que informa un cliente. {@code time} es cuándo ocurrió en su equipo. */
  record Event(String action, String path, long time) {}

  private static final Set<String> ACTIONS = Set.of("create", "update", "delete");
  private static final BlockingQueue<String> LINES = new ArrayBlockingQueue<>(10_000);
  private static final AtomicLong DROPPED = new AtomicLong();

  static {
    if (ENABLED) {
      var writer =
          new Thread(
              () -> {
                try {
                  while (true) {
                    System.out.println(LINES.take());
                    long lost = DROPPED.getAndSet(0);
                    if (lost > 0)
                      System.out.println("{\"event\":\"activity_dropped\",\"count\":" + lost + "}");
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              },
              "activity-log");
      writer.setDaemon(true);
      writer.start();
    }
  }

  private ActivityLog() {}

  static boolean valid(List<Event> events) {
    return events != null
        && events.size() <= MAX_BATCH
        && events.stream()
            .allMatch(
                e ->
                    e != null
                        && e.action != null
                        && ACTIONS.contains(e.action)
                        && e.path != null
                        && !e.path.isEmpty()
                        && e.path.length() <= 1024);
  }

  static void add(String user, String device, String group, List<Event> events) {
    for (var e : events) {
      // Las rutas de carpeta acaban en "/".
      boolean folder = e.path.endsWith("/");
      String path = folder ? e.path.substring(0, e.path.length() - 1) : e.path;
      var line = new LinkedHashMap<String, Object>();
      line.put("event", "activity");
      line.put("time", Instant.ofEpochMilli(e.time).toString());
      line.put("user", user);
      line.put("device", device);
      line.put("group", group);
      line.put("action", e.action);
      line.put("type", folder ? "folder" : "file");
      // La carpeta afectada: ella misma, o la que contiene el archivo ("" si es la raíz).
      line.put("folder", folder ? path : path.substring(0, Math.max(0, path.lastIndexOf('/'))));
      line.put("path", path);
      try {
        // JSON escapa los saltos de línea: un nombre no puede falsificar otra línea.
        if (!LINES.offer(Server.JSON.writeValueAsString(line))) DROPPED.incrementAndGet();
      } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
        DROPPED.incrementAndGet();
      }
    }
  }
}
