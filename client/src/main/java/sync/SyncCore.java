package sync;

import java.util.*;
import java.util.stream.Stream;

/**
 * Java 21. Un estado por (grupo, ruta relativa normalizada). Solo metadatos. Los bytes de cada
 * contenido se conservan en el cliente. Entradas previamente autenticadas y validadas por el
 * agente.
 */
public final class SyncCore {
  private SyncCore() {}

  public record Version(
      Map<String, Long> clock, String author, long modifiedMs, Optional<String> sha256) {
    public Version {
      clock = Map.copyOf(clock);
      Objects.requireNonNull(sha256);
      if (!clock.containsKey(author)
          || clock.values().stream().anyMatch(n -> n <= 0)
          || clock.keySet().stream().anyMatch(String::isBlank)
          || sha256.filter(s -> !s.matches("[0-9a-f]{64}")).isPresent())
        throw new IllegalArgumentException("Versión inválida");
    }

    public boolean deleted() {
      return sha256.isEmpty();
    }

    // Esta versión incluye todas las operaciones de la otra.
    boolean covers(Version other) {
      return other.clock.entrySet().stream()
          .allMatch(e -> clock.getOrDefault(e.getKey(), 0L) >= e.getValue());
    }
  }

  /**
   * Usar solo las versiones sobre las que se editó. Para resolver un conflicto explícitamente,
   * pasar todas las variantes revisadas. El contador de cada equipo es duradero, creciente y nunca
   * se reutiliza.
   */
  public static Version edit(
      Collection<Version> bases,
      String device,
      long sequence,
      long modifiedMs,
      Optional<String> hash) {
    Map<String, Long> clock = new HashMap<>();
    for (var base : bases) base.clock.forEach((k, v) -> clock.merge(k, v, Long::max));
    if (sequence <= clock.getOrDefault(device, 0L))
      throw new IllegalArgumentException("Contador reutilizado");
    clock.put(device, sequence);
    return new Version(clock, device, modifiedMs, hash);
  }

  /** Conserva todos los máximos causales. No decide por orden de llegada. */
  public static Set<Version> merge(Collection<Version> local, Collection<Version> remote) {
    var all = Stream.concat(local.stream(), remote.stream()).distinct().toList();
    Set<Version> heads = new HashSet<>();
    for (Version v : all) {
      boolean superseded = false;
      for (Version w : all) {
        if (v.equals(w)) continue;
        if (v.clock.equals(w.clock))
          throw new IllegalArgumentException("Mismo vector con metadatos diferentes");
        if (w.covers(v)) superseded = true;
      }
      if (!superseded) heads.add(v);
    }
    return Set.copyOf(heads);
  }

  /**
   * Política propia. Ante borrado concurrente, se conserva la edición y se avisa. Si el borrado es
   * posterior, gana antes, en merge(). Cada contenido distinto solo aparece una vez en la vista.
   */
  public record View(Optional<Version> main, List<Version> copies, boolean deleteConflict) {}

  public static View view(Set<Version> heads) {
    var order =
        Comparator.comparingLong(Version::modifiedMs)
            .reversed()
            .thenComparing(Version::author)
            .thenComparing(v -> v.sha256.orElse(""));
    var byHash = new LinkedHashMap<String, Version>();
    heads.stream()
        .filter(v -> !v.deleted())
        .sorted(order)
        .forEach(v -> byHash.putIfAbsent(v.sha256.orElseThrow(), v));
    var live = List.copyOf(byHash.values());
    return new View(
        live.stream().findFirst(),
        live.stream().skip(1).toList(),
        !live.isEmpty() && heads.stream().anyMatch(Version::deleted));
  }
}
