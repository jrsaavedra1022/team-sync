package sync;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Lo que este equipo no sincroniza, según la lista de la ventana. Una regla por línea: {@code *} y
 * {@code ?} dentro de un nombre, {@code **} a través de carpetas, {@code /} inicial para anclar a la
 * raíz y {@code /} final para que solo valga para carpetas. Sin reglas se sincroniza todo.
 */
final class Exclusions {
  private record Rule(Pattern pattern, boolean anchored, boolean folderOnly) {}

  private final List<Rule> rules = new ArrayList<>();

  Exclusions(List<String> lines) {
    for (String raw : lines) {
      String line = Normalizer.normalize(raw.strip(), Normalizer.Form.NFC).replace('\\', '/');
      if (line.isEmpty() || line.startsWith("//")) continue;
      boolean folderOnly = line.endsWith("/");
      if (folderOnly) line = line.substring(0, line.length() - 1);
      boolean anchored = line.contains("/");
      if (line.startsWith("/")) line = line.substring(1);
      if (line.isEmpty()) continue;
      var regex = new StringBuilder();
      for (int i = 0; i < line.length(); i++) {
        char c = line.charAt(i);
        if (c == '*' && i + 1 < line.length() && line.charAt(i + 1) == '*') {
          regex.append(".*");
          i++;
        } else if (c == '*') regex.append("[^/]*");
        else if (c == '?') regex.append("[^/]");
        else regex.append(Pattern.quote(String.valueOf(c)));
      }
      rules.add(
          new Rule(
              Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE),
              anchored,
              folderOnly));
    }
  }

  /** La ruta de una carpeta acaba en "/". Excluir una carpeta excluye todo lo que tiene dentro. */
  boolean matches(String path) {
    if (rules.isEmpty()) return false;
    boolean folder = path.endsWith("/");
    String[] parts = path.split("/");
    var prefix = new StringBuilder();
    for (int i = 0; i < parts.length; i++) {
      if (i > 0) prefix.append('/');
      prefix.append(parts[i]);
      boolean isFolder = folder || i < parts.length - 1;
      for (var r : rules)
        if ((isFolder || !r.folderOnly)
            && r.pattern.matcher(r.anchored ? prefix : parts[i]).matches()) return true;
    }
    return false;
  }
}
