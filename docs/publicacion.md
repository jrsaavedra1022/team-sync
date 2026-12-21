# Descargas y publicación

## Instalar sin compilar

Para usar el cliente, instala Java 21 y descarga [team-sync.zip](https://jrsaavedra1022.github.io/team-sync/team-sync.zip). Extrae `team-sync.jar` en una carpeta independiente y sigue la [guía de conexión](cliente.md#registro). Pages entrega el último cliente verificado de `main`. Para instalar exactamente la misma versión en todos los equipos usa una [release](https://github.com/jrsaavedra1022/team-sync/releases).

En una carpeta vacía, descarga los archivos de una versión concreta con GNU Wget. Para obtener la última versión estable usa `base=https://github.com/jrsaavedra1022/team-sync/releases/latest/download`.

```bash
set -eu
base=https://github.com/jrsaavedra1022/team-sync/releases/download/v0.6.0
for file in team-sync.jar sync-server.jar team-sync.zip SHA256SUMS; do
  wget -O "$file" "$base/$file"
done
if command -v sha256sum >/dev/null; then
  sha256sum -c SHA256SUMS
else
  shasum -a 256 -c SHA256SUMS
fi
```

Comprueba las tres entradas antes de ejecutar los JAR. La suma detecta descargas corruptas. Para comprobar la procedencia, verifica también el repositorio, el tag y la ejecución de Actions que creó la release. Si solo necesitas el servidor, descarga `sync-server.jar` y `SHA256SUMS`, extrae la línea del servidor y verifica con `grep '  sync-server.jar$' SHA256SUMS | shasum -a 256 -c -`.

```bash
# Cliente de escritorio
java -jar team-sync.jar
# Alternativa con panel web local
java -jar team-sync.jar web
```

Para el servidor prepara primero [config.json](despliegue.md#servidor-sin-estado-recomendado-para-pods-efímeros) en un directorio privado. En una terminal distinta ejecuta una de estas opciones.

```bash
SYNC_CONFIG="$PWD/config.json" java -jar sync-server.jar
```

```bash
docker pull ghcr.io/jrsaavedra1022/team-sync-server:0.6.0
```

Consulta los [ejemplos de Docker y Kubernetes](despliegue.md) para arrancar el contenedor. Para despliegues repetibles fija la versión o el digest de GHCR. La imagen se construye para Linux amd64 y contiene el mismo JAR de servidor de la release. El alias `latest` sigue la versión estable más reciente.

## Publicar desde main

El flujo [Verify](../.github/workflows/verify.yml) compila con Java 21 y ejecuta pruebas unitarias, la demo, los dos modos del servidor, el panel, la sincronización con TLS y la recuperación de 100 MiB. [El empaquetador](../deploy/package.py) genera `build/release` y `build/pages` desde cero. Solo el cliente entra en el ZIP.

- Un push a `main` publica en Pages el HTML de `site/`, la captura y el ZIP recién compilado con su SHA-256. Usa **Settings → Pages → GitHub Actions**. La antigua rama `gh-pages` ya no interviene. El botón añade al enlace un identificador derivado del SHA-256 del ZIP para renovar la caché cuando cambie el contenido. La ruta directa `team-sync.zip` sigue disponible.
- Las solicitudes de cambio solo ejecutan verificaciones. Los permisos de publicación se limitan a los trabajos de Pages y de entrega.
- Para preparar una versión, actualiza `build.gradle`, las etiquetas de imagen en `deploy/k8s/`, el historial y los ejemplos. Integra los cambios en `main` y espera a que Verify termine correctamente.
- Desde una copia limpia, sincroniza `main` y crea una etiqueta nueva. El ejemplo usa una versión futura.

```bash
git switch main
git pull --ff-only origin main
git tag -a v0.6.0 -m "Team Sync 0.6.0"
git push origin v0.6.0
```

La etiqueta debe tener formato `vX.Y.Z`, coincidir con Gradle y apuntar a un commit de `main`. El flujo vuelve a verificar ese commit, arranca la imagen y compara su JAR con el de la release. Publica la imagen con `X.Y.Z` en GHCR y adjunta los dos JAR, el ZIP y `SHA256SUMS` a GitHub Releases. Después comprueba los archivos públicos mediante Wget. Las notas se leen del apartado `## X.Y.Z` de `CHANGELOG.md`. Si falta, GitHub las genera. No reutilices etiquetas ya publicadas.

El flujo usa el token temporal de GitHub Actions. En la primera publicación de un paquete revisa su visibilidad en GitHub Packages y comprueba el acceso anónimo antes de comunicar la descarga. Las credenciales de los usuarios, el archivo de configuración y las claves de firma se administran fuera de los artefactos.

### Reintentar una entrega

Si la compilación de la etiqueta pasó y falló la entrega antes de crear la release, usa **Actions → Verify → Run workflow**. Selecciona `main` e indica la etiqueta exacta en `retry_tag`. El flujo comprueba que el commit pertenece a `main` y reutiliza los binarios de la verificación correcta de esa etiqueta durante los siete días de retención. No mueve la etiqueta. Si la release ya existe, revisa sus archivos y las descargas antes de publicar una nueva versión.
