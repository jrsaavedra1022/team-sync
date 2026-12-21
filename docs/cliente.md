# Conectar un equipo a un servidor existente

Pide al administrador la dirección HTTPS y tus credenciales: un usuario y una contraseña propios, o bien una invitación de un solo uso si el servidor usa el modo anterior. El cliente se distribuye en el mismo repositorio que el servidor. Si solo vas a participar, basta con compilar y ejecutar el módulo `client`. Las credenciales de administración pertenecen al responsable del servidor.

## Instalar

Descarga el [ZIP del cliente](https://jrsaavedra1022.github.io/team-sync/) o elige una [versión con SHA-256](publicacion.md). Descomprime el ZIP y abre `team-sync.jar` con Java 21. La opción `web` inicia el panel del navegador. Para usar la misma versión en el grupo, coordina la actualización de todos los equipos.

Si ya tienes el JAR, ve al [registro](#registro). Para compilarlo necesitas Git, JDK 21 y conexión a Internet la primera vez. Tanto `java -version` como `javac -version` deben indicar 21. En Windows usa PowerShell y en macOS o Linux abre una terminal.

```sh
git clone https://github.com/jrsaavedra1022/team-sync.git
cd team-sync
```

Elige los comandos de tu sistema desde la raíz del proyecto.

**macOS y Linux**

```sh
./gradlew :client:bootJar
java -jar client/build/libs/team-sync.jar
```

**Windows**

```powershell
.\gradlew.bat :client:bootJar
java -jar .\client\build\libs\team-sync.jar
```

Para distribuir el cliente, copia únicamente `team-sync.jar` a una máquina con Java 21. Cada equipo debe generar su propia identidad. Nunca copies `client.json` ni el directorio privado de otro participante.

## Actualizar el cliente

Si vienes de un cliente sin **Check for updates**, cierra la aplicación desde la bandeja, extrae el ZIP en una carpeta temporal y sustituye solo `team-sync.jar` en su ubicación habitual. Conserva el perfil, el índice y la carpeta de datos. Abre el cliente con Java 21 y comprueba que el número de versión coincida con el publicado. Evita ejecutar dos clientes con el mismo perfil.

La versión instalada aparece abajo a la izquierda de la ventana. En la pantalla de acceso, a la derecha del pie, hay un enlace **Check for updates** que funciona sin iniciar sesión. Con perfil, en la configuración, **Check for updates** consulta la última versión publicada en GitHub. Si hay una nueva, el botón pasa a **Update to X**: descarga el jar, comprueba su SHA-256 y su versión, muestra una barra con el avance, cierra el programa y lo abre otra vez con su ventana, sin repetir el acceso. Si la versión nueva no arranca en unos segundos, vuelve a la anterior (queda una copia como `team-sync.jar.old`). El resultado se anota en `update.log` del perfil. Sin ventana: `java -jar team-sync.jar update`.

Solo se ofrecen versiones publicadas como release de GitHub, y el cliente debe ejecutarse desde `team-sync.jar`. Con otra dirección de GitHub, usa `SYNC_UPDATE_REPO`.

## Registro

1. Si recibiste el JAR, ábrelo con doble clic o ejecuta `java -jar team-sync.jar` desde su directorio. Aparece el icono junto al reloj y, si todavía no hay perfil, la ventana de acceso.
2. Sin bandeja del sistema, o si lo arrancas con `java -jar team-sync.jar web`, abre el enlace completo que imprime el cliente. Es privado, funciona en ese equipo y cambia al reiniciar. El panel de administración del servidor tiene otra dirección.
3. Introduce la dirección base del servidor, por ejemplo `https://sync.example.org`, un nombre para este equipo y la ruta absoluta de una carpeta nueva. Elige una ubicación independiente del repositorio, del perfil y de otros sincronizadores. Si la carpeta contiene archivos compatibles, se compartirán con todo el grupo.
4. Escribe tu usuario y tu contraseña, confirma el alcance y pulsa **Sign in** (en el panel web, **Link device**). Con el servidor sin estado el equipo queda vinculado al instante. Por terminal, `join` pide el código de invitación: pulsa Intro para dejarlo vacío y escribir usuario y contraseña.
5. Con el modo de invitaciones, pega el código en lugar de usuario y contraseña y compara la huella completa con el administrador hasta que apruebe el equipo. Después deja el agente activo y comprueba que hay otro equipo conectado al mismo grupo.

Tu contraseña solo se usa en el alta. El cliente guarda el token que le entrega el servidor, no la contraseña. Un usuario puede conectar varios equipos a la vez hasta el límite que fije el administrador. Si el administrador te retira o cambia tu acceso, el cliente se detiene con `Autorización denegada`. Pide credenciales nuevas y registra el equipo en un perfil limpio.

El administrador determina el grupo al emitir la invitación. Cada perfil sincroniza una carpeta y todos sus subdirectorios compatibles. Los cambios y borrados se propagan en ambos sentidos.

## Icono en la bandeja

`java -jar team-sync.jar`, o `tray`, añade un icono junto al reloj (barra de menú en macOS) y no usa el navegador. Un clic abre una ventana pequeña:

- Sin perfil, pide servidor, nombre del equipo, carpeta, usuario y contraseña. También admite un código de invitación.
- Con perfil, muestra un interruptor para conectar y desconectar y, debajo, **Sync now**.
- La ruedita de abajo a la derecha abre la configuración. Permite cambiar el servidor y el nombre del equipo. Para otro usuario o carpeta, **Change user or folder** desvincula el equipo y vuelve al acceso. Los archivos se quedan donde están y el estado anterior se aparta en una carpeta `anterior-…` del perfil.

El color del icono indica el estado: azul conectado (gira mientras transfiere), ámbar esperando a otros equipos o sin configurar, gris desconectado y rojo si hay un error de conexión. La ventana se oculta con la X de arriba a la derecha o con Esc. Un clic en el icono la trae al frente si ya está abierta; hacer clic fuera no la cierra. Para salir usa el menú del clic derecho, que ofrece **Connect** o **Disconnect**, **Sync now**, **Open** y **Quit**.

- **Sync now** adelanta el escaneo completo de la carpeta, envía el resumen a los pares conectados y, si no había conexión, salta la espera del reintento. Sin otro equipo conectado no hay con quién sincronizar y el estado será "Esperando otros equipos".
- **Disconnect** cierra la conexión y deja de vigilar la carpeta. Al conectar se reconcilian los cambios de ambos lados, y los borrados hechos mientras tanto se propagan igual que cualquier otro.
- Es el modo por defecto. Para usar el panel en el navegador, ejecuta `java -jar team-sync.jar web`. Si tu sistema no tiene bandeja, el cliente lo indica y continúa así.
- En Linux la bandeja depende del escritorio. En GNOME suele requerir una extensión de indicadores.

## Redes de empresa, VPN y proxy

El cliente usa el proxy configurado en Windows o macOS y confía en los certificados instalados en el sistema, además de los de Java. Así funciona con VPN o proxies que inspeccionan HTTPS. Al activar o quitar la VPN puede tardar alrededor de un minuto en reconectar; **Sync now** adelanta el reintento. No admite proxies que pidan usuario y contraseña. Para indicar un proxy a mano usa `java -Dhttps.proxyHost=proxy.empresa -Dhttps.proxyPort=8080 -jar team-sync.jar`.

**Sync now** relee la carpeta completa e intercambia todo el índice con los equipos conectados.

## Qué se sincroniza

Todo, también los archivos que empiezan por punto. En la ruedita, **Exclude** permite escribir lo que este equipo no quiere enviar ni recibir, una regla por línea: `*.tmp`, `node_modules/`, `.env`, `/borradores`. Excluir algo no lo borra en ningún equipo. Si compartes un repositorio de Git, conviene excluir `.git/`.

Si dos equipos cambian el mismo archivo sin haberse visto, gana el más reciente y el otro queda al lado como `nombre.sync-conflict-fecha-equipo.ext`. Lo que borra otro equipo se guarda en la papelera del perfil (**Advanced > Open deleted files**) los días que indiques.

## Comprobar la sincronización

Crea un archivo de texto con un nombre nuevo en el primer equipo. Comprueba el contenido en el segundo, añade una línea allí y confirma que aparece en el primero. Revisa pendientes, conflictos y omisiones en ambos paneles. Un contador de pendientes a cero por sí solo no confirma la entrega.

Cerrar el navegador deja el agente activo. Si lo lanzaste en la terminal, Ctrl+C lo detiene. Vuelve a ejecutar el mismo JAR con el mismo perfil para reconectar. El JAR por sí solo no instala un servicio de inicio automático.

## Varios perfiles

El perfil predeterminado se guarda en `.sync-client` dentro del directorio personal. Para un segundo grupo, abre otra terminal, elige una carpeta compartida distinta y establece un perfil nuevo antes de arrancar. Usa la misma variable en cada inicio posterior. El puerto automático evita colisiones entre paneles.

```sh
SYNC_CLIENT_HOME="$HOME/.sync-client-proyecto" java -jar client/build/libs/team-sync.jar
```

```powershell
$env:SYNC_CLIENT_HOME = Join-Path $HOME ".sync-client-proyecto"
java -jar .\client\build\libs\team-sync.jar
```

## Conflictos

El cliente conserva las ramas concurrentes en el índice. Las copias alternativas quedan junto al archivo, con `.sync-conflict-` en el nombre, y se sincronizan como cualquier otro. La copia de una copia queda bajo `conflicts` en el perfil. Los JSON de `index` permiten identificar la ruta y las huellas de contenido. Consulta la [regla de selección](protocolo.md#ediciones-simultáneas).

Antes de resolver, respalda todas las variantes fuera de la carpeta compartida. Detén el cliente de ese perfil y prepara el archivo que quieres conservar en la ruta original. Si falta, resolver confirma el borrado. Desde la raíz del repositorio ejecuta lo siguiente con la ruta relativa correcta y el mismo perfil.

```sh
java -jar client/build/libs/team-sync.jar resolve "Documentos/plan.txt"
java -jar client/build/libs/team-sync.jar
```

## Si algo falla

| Síntoma | Qué revisar |
| --- | --- |
| Enlace local rechazado | Abre el enlace completo del último arranque, incluido el fragmento privado. |
| Perfil en uso | Busca el agente ya activo. Evita iniciar dos procesos sobre el mismo perfil. |
| Pendiente de aprobación | El administrador debe validar la huella. Canjear el código solo registra el equipo. |
| Esperando otros equipos | Comprueba que otro participante aprobado del mismo grupo esté conectado y tenga los datos. |
| Error de conexión | Verifica DNS, certificado HTTPS y reenvío de `/v2/link` en el proxy. |
| Archivo omitido | Revisa el límite en ambos equipos, el espacio libre y las exclusiones del [README](../README.md#configuración-y-operación). |
| Se borró el marcador `.sync-root` | No hay que hacer nada: el cliente lo vuelve a escribir. |
| Se borró, movió o vació la carpeta | El cliente la recrea y la descarga de nuevo de los demás equipos. No se propaga como borrado. |

Para revisar el estado usa `java -jar client/build/libs/team-sync.jar status` con el mismo perfil. Consulta [límites y limpieza](limites.md) y [seguridad](../SECURITY.md).

## Interpretar el progreso

La flecha ↓ indica recepción y ↑ indica envío. Cada fila muestra archivos terminados sobre el total, porcentaje, velocidad y, cuando hay suficientes datos, tiempo restante aproximado. El tiempo puede cambiar si varía la conexión o se solicitan más archivos. La confirmación de los inventarios puede tardar unos segundos después del último bloque.

Comprueba que los equipos esperados estén conectados y que aparezca **Your folder is in sync.** Para automatizar la supervisión consulta [las métricas de status.json](limites.md#velocidad-y-tiempo-restante).
