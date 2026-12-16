package sync;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

public class SyncTest {
  static int passed;

  static void check(boolean condition, String label) {
    if (!condition) throw new AssertionError(label);
    System.out.println("OK " + label);
    passed++;
  }

  static Optional<String> hash(String text) throws Exception {
    return Optional.of(
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8))));
  }

  @org.junit.jupiter.api.Test
  void convergence() throws Exception {
    var a = SyncCore.edit(List.of(), "A", 1, 100, hash("inicial"));
    var b = SyncCore.edit(List.of(a), "B", 1, 20, hash("url"));
    var c = SyncCore.edit(List.of(a), "C", 1, 30, hash("header"));
    var d = SyncCore.edit(List.of(a), "D", 1, 30, hash("body"));
    var e = SyncCore.edit(List.of(b), "A", 2, 15, hash("editado"));
    check(SyncCore.merge(Set.of(a), Set.of(b)).equals(Set.of(b)), "causalidad antes que reloj");
    var bc = SyncCore.merge(Set.of(b), Set.of(c));
    check(
        SyncCore.view(bc).main().orElseThrow().equals(c)
            && SyncCore.view(bc).copies().equals(List.of(b)),
        "dos ediciones concurrentes");
    check(SyncCore.view(Set.of(c, d)).main().orElseThrow().equals(c), "empate por ID");
    check(SyncCore.merge(bc, bc).equals(bc), "reenvío sin duplicados");
    var same = SyncCore.edit(List.of(a), "D", 2, 40, hash("header"));
    check(
        SyncCore.view(SyncCore.merge(Set.of(c), Set.of(same))).copies().isEmpty(),
        "mismo contenido");
    var del = SyncCore.edit(List.of(b), "B", 2, 50, Optional.empty());
    check(
        SyncCore.merge(Set.of(del), Set.of(a, b)).equals(Set.of(del))
            && SyncCore.view(Set.of(del)).main().isEmpty(),
        "reconexión tras borrado sin resurrección");
    check(
        SyncCore.view(SyncCore.merge(Set.of(del), Set.of(c))).deleteConflict(),
        "borrado concurrente con edición");
    var resolved = SyncCore.edit(bc, "A", 3, 5, hash("url y header"));
    check(
        SyncCore.merge(bc, Set.of(resolved)).equals(Set.of(resolved)),
        "resolución manual de ambas ramas");
    var expected = Set.of(c, d, e);
    var versions = List.of(b, c, d, e);
    int n = 0;
    for (var i : versions)
      for (var j : versions)
        for (var k : versions)
          for (var l : versions) {
            var inputs = List.of(i, j, k, l);
            if (new HashSet<>(inputs).size() != 4) continue;
            var heads = Set.of(a);
            for (var v : inputs) heads = SyncCore.merge(heads, Set.of(v));
            if (!heads.equals(expected) || !SyncCore.view(heads).equals(SyncCore.view(expected)))
              throw new AssertionError("No converge");
            n++;
          }
    check(n == 24, "cuatro equipos, 24 órdenes de entrega y tres ramas finales");
    check(
        SyncCore.merge(Set.of(b), Set.of(e)).equals(Set.of(e)),
        "edición posterior sustituye solo su rama");
    boolean rejected = false;
    try {
      SyncCore.edit(List.of(b), "B", 1, 900, hash("otro"));
    } catch (IllegalArgumentException ex) {
      rejected = true;
    }
    check(rejected, "rechaza contador local que no supera la base");
    System.out.println(passed + " pruebas superadas");
  }
}
