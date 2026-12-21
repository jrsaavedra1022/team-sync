# Team Sync

Sincroniza una carpeta entre varios equipos con Java 21. Cada equipo puede crear, editar y borrar archivos. El cliente se maneja desde un icono junto al reloj; también incluye un panel web local. El servidor autentica a los equipos y reenvía bloques cifrados en memoria. No almacena el contenido. El registro opcional de actividad revela rutas al servidor y está desactivado por defecto. Necesitas el servidor y al menos un equipo conectado que tenga la versión buscada.

```text
Equipo A  ── HTTPS / WSS ──►  Relé  ◄── HTTPS / WSS ──  Equipo B
Carpeta e índice locales      Registro de equipos       Carpeta e índice locales
```

Pensado para grupos pequeños de confianza. El administrador controla las altas. Cada miembro aprobado puede modificar toda la carpeta. Los borrados se propagan. Mantén respaldos y empieza con una carpeta vacía de prueba.

## Descargas

La versión **0.6.0** ajusta las transferencias a la conexión y muestra velocidad, progreso y tiempo estimado en ambos sentidos. Consulta las [novedades](CHANGELOG.md#060) y la [guía para actualizar el cliente](docs/cliente.md#actualizar-el-cliente).

[Cliente ZIP para Java 21](https://jrsaavedra1022.github.io/team-sync/) · [GitHub Releases](https://github.com/jrsaavedra1022/team-sync/releases/latest) · [Instalación, SHA-256 y publicación](docs/publicacion.md)

Para descargar el servidor en un directorio vacío y verificar su integridad en Linux o macOS:

```bash
base=https://github.com/jrsaavedra1022/team-sync/releases/latest/download
wget -O sync-server.jar "$base/sync-server.jar" &&
  wget -O SHA256SUMS "$base/SHA256SUMS" &&
  grep '  sync-server.jar$' SHA256SUMS | shasum -a 256 -c -
```

La imagen del servidor está disponible en GHCR. Consulta la [configuración para Docker y Kubernetes](docs/despliegue.md).

```bash
docker pull ghcr.io/jrsaavedra1022/team-sync-server:0.6.0
```

## Empezar

| Si quieres… | Sigue estos pasos |
| --- | --- |
| Unirte a un grupo existente | [Descarga el cliente y registra tu equipo](docs/cliente.md). |
| Probar en una máquina | Compila ambos módulos y ejecuta la demo local de esta página. |
| Administrar equipos | [Inicia el servidor](#administración-desde-el-navegador) y crea una invitación para cada equipo. |
| Desplegar un servidor | [Docker, Kubernetes e Istio](docs/despliegue.md). |
| Servidor en un pod efímero | [Modo sin estado](docs/despliegue.md#servidor-sin-estado-recomendado-para-pods-efímeros): un archivo de configuración con un usuario y una contraseña por miembro. Sin disco, sin invitaciones. |

### Descargar y compilar

Necesitas Git y un JDK 21. El repositorio incluye el wrapper de Gradle. La primera compilación requiere Internet. Clona el repositorio en un directorio distinto de la carpeta que vas a sincronizar.

```sh
git clone https://github.com/jrsaavedra1022/team-sync.git
cd team-sync
java -version
javac -version
```

Ambos comandos deben mostrar la versión 21. Desde la raíz elige una tarea.

| Objetivo | macOS y Linux | PowerShell en Windows |
| --- | --- | --- |
| Solo cliente | `./gradlew :client:bootJar` | `.\gradlew.bat :client:bootJar` |
| Solo servidor | `./gradlew :server:bootJar` | `.\gradlew.bat :server:bootJar` |
| Compilar y ejecutar pruebas unitarias | `./gradlew build` | `.\gradlew.bat build` |

El cliente queda en `client/build/libs/team-sync.jar` y el servidor en `server/build/libs/sync-server.jar`. Cada JAR se ejecuta con Java 21. Si ya recibiste el JAR del cliente de una fuente de confianza, puedes pasar directamente al [registro](docs/cliente.md#registro).

### Demo local

Después de compilar ambos módulos, ejecuta `bash demo-mac.command --check` en macOS o Linux. Usa el puerto local 18787 y dos perfiles temporales. Al finalizar deben aparecer `A -> B verificado` y `B -> A verificado`. Omite `--check` para mantener la demo activa hasta pulsar Intro. Los datos de prueba quedan en el directorio temporal que muestra la consola.

## Administración desde el navegador

Para crear un servidor nuevo, compila el módulo del servidor y configura el usuario y la contraseña. Estos ejemplos requieren Python 3 para generar el verificador. Elige un nombre de administrador propio.

**macOS y Linux**

```sh
export SYNC_WEB_USER=operador
export SYNC_WEB_PASSWORD_HASH
SYNC_WEB_PASSWORD_HASH="$(python3 deploy/web-hash.py)" && \
  java -jar server/build/libs/sync-server.jar
```

**PowerShell en Windows**

```powershell
$env:SYNC_WEB_USER = "operador"
$verificador = py -3 deploy/web-hash.py
if ($LASTEXITCODE -ne 0) { throw "No se generó el verificador" }
$env:SYNC_WEB_PASSWORD_HASH = $verificador
java -jar server/build/libs/sync-server.jar
```

Abre [el panel local del servidor](http://127.0.0.1:8787) en esa máquina. Las variables de estos ejemplos duran lo que dura la terminal. Para un servicio persistente, consulta [despliegue](docs/despliegue.md). Entre equipos usa un dominio HTTPS de confianza con soporte para WebSocket seguro.

1. En **Invitar equipo**, escribe un grupo y pulsa **Crear invitación**. Envía el código en privado. Caduca en diez minutos y sirve para un solo registro.
2. Cada participante sigue la [guía del cliente](docs/cliente.md). Para compartir con más personas genera otro código con el mismo nombre de grupo.
3. Comprueba el nombre, el grupo y los 64 caracteres de la huella por otro canal antes de pulsar **Aprobar**. La sincronización se inicia al aprobar.
4. Usa **Retirar** para cortar el acceso de un equipo. Las copias locales permanecen en ese equipo.

El servidor admite un usuario de administración web para todos los grupos. Los participantes usan identidades por dispositivo. Todos los equipos de un grupo pueden escribir y borrar. Para separar carpetas o participantes, crea grupos distintos y usa un perfil de cliente por carpeta.

### Administración por terminal

Puedes iniciar el servidor sin variables web y administrarlo con la CLI. Desde otra terminal de la misma máquina y con el mismo perfil del servidor, elige el comando que corresponda. Sustituye `HUELLA` por el identificador completo verificado.

```sh
java -jar server/build/libs/sync-server.jar invite Proyecto
java -jar server/build/libs/sync-server.jar list
java -jar server/build/libs/sync-server.jar approve HUELLA
java -jar server/build/libs/sync-server.jar revoke HUELLA
```

### Servidor sin estado: un usuario por miembro

Si el servidor corre en un pod que puede reiniciarse o no tiene volumen fijo, no uses invitaciones. Escribe un archivo con los grupos y sus usuarios y arráncalo con `SYNC_CONFIG`.

```sh
python3 deploy/team-user.py ana   # imprime la contraseña y el fragmento JSON del usuario
SYNC_CONFIG=./config.json java -jar server/build/libs/sync-server.jar
```

Cada miembro recibe la URL, su usuario y su contraseña. Para retirarlo, borra su usuario del archivo. El servidor relee el archivo sin reiniciar. Guía completa en [despliegue](docs/despliegue.md#servidor-sin-estado-recomendado-para-pods-efímeros).

Quien tiene una contraseña válida entra en el grupo sin aprobación por huella y puede modificar y borrar toda la carpeta. Entrega las contraseñas por un canal privado, usa una por persona y rota la de quien la haya compartido. Con invitaciones conservas la aprobación manual.

## Configuración y operación

| Variable | Valor inicial | Uso |
| --- | --- | --- |
| SYNC_CLIENT_HOME | ~/.sync-client | Perfil privado, una carpeta por perfil |
| SYNC_UI_PORT | 0 | Puerto local automático del panel |
| SYNC_MAX_FILE_MIB | 500 | Límite por archivo en ambos extremos, de 1 a 4096 |
| SYNC_PARTIAL_HOURS | 72 | Conservación de descargas inactivas |
| SYNC_CACHE_HOURS | 24 | Antigüedad mínima para retirar objetos sin referencias |
| SYNC_CLEANUP_MINUTES | 60 | Intervalo de limpieza, de 1 a 1440 |
| SYNC_WEB_USER | Sin definir | Nombre de la cuenta de administración web |
| SYNC_WEB_PASSWORD_HASH | Sin definir | Verificador generado con `deploy/web-hash.py` |
| SERVER_ADDRESS | 127.0.0.1 | Dirección de escucha del servidor fuera de Docker |
| SERVER_PORT | 8787 | Puerto HTTP del servidor |
| SYNC_SERVER_HOME | ~/.sync-server | Bloqueo y, sin SYNC_CONFIG, identidades, permisos e invitaciones |
| SYNC_CONFIG | Sin definir | Archivo de configuración declarativa. Activa el modo sin estado |
| SYNC_ACTIVITY_LOG | false | Con true, registro de actividad por la salida estándar |
| SYNC_ADMIN_FILE | SYNC_WEB_USER | Sin definir | Nombre de la cuenta de administración web |
| SYNC_WEB_PASSWORD_HASH | Sin definir | Verificador generado con `deploy/web-hash.py` |
| SERVER_ADDRESS | 127.0.0.1 | Dirección de escucha del servidor fuera de Docker |
| SERVER_PORT | 8787 | Puerto HTTP del servidor |
| SYNC_SERVER_HOME/admin.key | Archivo privado de administración |
| SYNC_ADMIN_URL | http://127.0.0.1:8787 | Dirección para la CLI administrativa |

El panel permite guardar los tres valores de limpieza en caliente. Una vez guardados, retention.json tiene prioridad sobre las variables. El valor 0 en horas desactiva la categoría. Más detalles en [Límites y recuperación](docs/limites.md).

Para automatizar usa los comandos del cliente `join` (alta interactiva), `run` (sin panel), `status` y `resolve "Documentos/plan.txt"` (con el agente detenido). Una edición simultánea conserva las variantes junto al archivo, con .sync-conflict- en el nombre. Revisa las copias y respáldalas antes de resolver. Resolver elige el contenido actual, incluido el borrado si falta el archivo. Consulta [Protocolo](docs/protocolo.md).

El cliente sincroniza todos los tipos de archivo, incluidos los que empiezan por punto. Cada equipo puede excluir lo que quiera desde la ruedita, en Exclude. Las carpetas, también vacías, se crean y se borran en todos los equipos; lo que borra otro equipo se guarda 30 días en la papelera del perfil. Los enlaces simbólicos y los nombres que Windows no admite se omiten y se avisan en la ventana. No sincroniza permisos ni atributos especiales. No uses la misma carpeta con otro sincronizador. Evita secretos, rutas problemáticas entre plataformas y árboles grandes. El MVP usa hasta 64 identidades por historial.

## API del servidor

El panel obtiene una sesión de 30 minutos con el usuario y la contraseña. La administración de equipos e invitaciones admite como Bearer el token de sesión o la clave de la CLI. Cada cliente canjea una invitación y usa su propio Bearer para consultar el grupo y abrir el WebSocket.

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
