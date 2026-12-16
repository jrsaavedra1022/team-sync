# Team Sync

Sincroniza una carpeta entre varios equipos con Java 21. Cada equipo puede crear, editar y borrar archivos. El cliente incluye un panel web local. El servidor coordina las invitaciones y reenvía bloques cifrados en memoria. No guarda archivos, rutas ni inventarios de contenido. Necesitas el servidor y al menos un equipo conectado que tenga la versión buscada.

```text
Equipo A  ── HTTPS / WSS ──►  Relé  ◄── HTTPS / WSS ──  Equipo B
Carpeta e índice locales      Registro de equipos       Carpeta e índice locales
```

Pensado para grupos pequeños de confianza. El administrador controla las altas. Cada miembro aprobado puede modificar toda la carpeta. Los borrados se propagan. Mantén respaldos y empieza con una carpeta vacía de prueba.

## Compilar y probar

Con JDK 21 desde la raíz, ejecuta `./gradlew build` en macOS o Linux y `.\gradlew.bat build` en Windows. La primera compilación descarga Gradle y las dependencias. Solo hace falta Java 21 para ejecutar los JAR.

| Aplicación | Resultado |
| --- | --- |
| Servidor | server/build/libs/sync-server.jar |
| Cliente | client/build/libs/sync-client.jar |

Para una demo local ejecuta `bash demo-mac.command --check`. Genera dos perfiles privados y comprueba archivos de texto en ambos sentidos. Omite `--check` para mantener la demo hasta pulsar Intro. Usa datos ficticios. Los directorios de la demo quedan en el área temporal del sistema.

## Administración desde el navegador

Con el servidor detenido configura el usuario y el verificador. Desde la raíz en macOS o Linux ejecuta lo siguiente.

```sh
export SYNC_WEB_USER=teamSync
export SYNC_WEB_PASSWORD_HASH="$(python3 deploy/web-hash.py)"
java -jar server/build/libs/sync-server.jar
```

Abre http://127.0.0.1:8787 en el mismo equipo o usa el dominio HTTPS del despliegue. Crea una invitación por cliente, compara la huella y pulsa **Aprobar**. El panel muestra contadores agregados y permite retirar equipos. El servidor mantiene la CLI independiente. Consulta la [configuración de Docker, Kubernetes e Istio](docs/despliegue.md).

## Conectar equipos

Los comandos siguientes se ejecutan desde la carpeta del JAR correspondiente.

1. En el servidor ejecuta `java -jar sync-server.jar`. Escucha en 127.0.0.1:8787 por defecto. En otra terminal con el mismo perfil ejecuta `java -jar sync-server.jar invite Proyecto`. Envía el código en privado. Cada equipo necesita su propio código de un uso, válido durante diez minutos. Repite el nombre de grupo para compartir.
2. En cada equipo ejecuta `java -jar sync-client.jar`. Abre el enlace privado que aparece en la terminal. Es local, cambia en cada arranque y permite modificar el perfil. No lo compartas. Introduce la dirección del relé, un nombre único, la ruta absoluta de una carpeta dedicada y el código. Confirma que deseas compartir sus archivos. Usa una ruta como `C:\Compartido` o `/Users/ana/Compartido`.
3. El administrador ejecuta `java -jar sync-server.jar list`, compara por otro canal la huella completa, el nombre y el grupo, y ejecuta `java -jar sync-server.jar approve HUELLA`. El cliente comienza a sincronizar automáticamente.
4. Guarda un archivo en A, comprueba que aparece en B y edítalo en B. El panel indica conexiones, transferencias y conflictos. Cerrar la pestaña deja el agente activo. Ctrl+C detiene el proceso. Al reiniciar, el mismo perfil reutiliza el registro.
5. Para retirar el acceso ejecuta `java -jar sync-server.jar revoke HUELLA`. Las copias ya recibidas permanecen en el equipo.

Para una prueba en **un solo ordenador** usa http://127.0.0.1:8787 y un SYNC_CLIENT_HOME distinto por proceso. Para equipos diferentes configura primero un dominio HTTPS de confianza y WebSocket seguro. Consulta [Docker y Kubernetes](docs/despliegue.md). No publiques directamente el puerto HTTP.

## Configuración y operación

| Variable | Valor inicial | Uso |
| --- | --- | --- |
| SYNC_CLIENT_HOME | ~/.sync-client | Perfil privado, una carpeta por perfil |
| SYNC_UI_PORT | 0 | Puerto local automático del panel |
| SYNC_MAX_FILE_MIB | 100 | Límite por archivo en ambos extremos, de 1 a 4096 |
| SYNC_PARTIAL_HOURS | 72 | Conservación de descargas inactivas |
| SYNC_CACHE_HOURS | 24 | Antigüedad mínima para retirar objetos sin referencias |
| SYNC_CLEANUP_MINUTES | 60 | Intervalo de limpieza, de 1 a 1440 |
| SYNC_SERVER_HOME | ~/.sync-server | Identidades, permisos, invitaciones y bloqueo |
| SYNC_ADMIN_FILE | SYNC_SERVER_HOME/admin.key | Archivo privado de administración |
| SYNC_ADMIN_URL | http://127.0.0.1:8787 | Dirección para la CLI administrativa |

El panel permite guardar los tres valores de limpieza en caliente. Una vez guardados, retention.json tiene prioridad sobre las variables. El valor 0 en horas desactiva la categoría. Más detalles en [Límites y recuperación](docs/limites.md).

Para automatizar usa los comandos del cliente `join` (alta interactiva), `run` (sin panel), `status` y `resolve "Documentos/plan.txt"` (con el agente detenido). Una edición simultánea conserva las variantes en el perfil privado bajo conflicts. Revisa las copias y respáldalas antes de resolver. Resolver elige el contenido actual, incluido el borrado si falta el archivo. Consulta [Protocolo](docs/protocolo.md).

El cliente excluye nombres que empiezan por punto, node_modules y extensiones pem, key, p12, pfx, jks, part y tmp. Rechaza enlaces simbólicos y nombres incompatibles. No sincroniza carpetas vacías, permisos ni atributos especiales. No uses la misma carpeta con otro sincronizador. Evita secretos, rutas problemáticas entre plataformas y árboles grandes. El MVP usa hasta 64 identidades por historial.

## API del servidor

Las operaciones de administración requieren la clave de administrador como Bearer. El cliente se registra con la invitación y después usa su propio Bearer.

| Método | Ruta | Uso |
| --- | --- | --- |
| POST, DELETE | /v1/session | Iniciar o cerrar la sesión web |
| POST | /v1/invites?group=Proyecto | Crear invitación |
| GET | /v1/devices | Listar equipos, permisos y contadores |
| POST | /v1/devices/{id}/approve | Autorizar |
| DELETE | /v1/devices/{id} | Revocar |
| POST | /v1/join | Canjear invitación |
| GET | /v1/me | Consultar permisos y pares |
| PUT | /v1/me/status | Informar contadores |
| WebSocket | /v2/link | Intercambiar mensajes cifrados |

[Decisiones de diseño](docs/diseno.md) · [Seguridad](SECURITY.md) · [Contribuir](CONTRIBUTING.md) · [Cambios](CHANGELOG.md) · [MIT](LICENSE). El wrapper de Gradle usa [Apache 2.0](docs/LICENSE-Apache-2.0.txt). Las dependencias conservan sus licencias.
