# Conectar un equipo a un servidor existente

Pide al administrador la dirección HTTPS y una invitación para tu grupo. El cliente se distribuye en el mismo repositorio que el servidor. Si solo vas a participar, basta con compilar y ejecutar el módulo `client`. Las credenciales de administración pertenecen al responsable del servidor.

## Instalar

Si ya tienes el JAR, ve al [registro](#registro). Para compilarlo necesitas Git, JDK 21 y conexión a Internet la primera vez. Tanto `java -version` como `javac -version` deben indicar 21. En Windows usa PowerShell y en macOS o Linux abre una terminal.

```sh
git clone https://github.com/jrsaavedra1022/team-sync.git
cd team-sync
```

Elige los comandos de tu sistema desde la raíz del proyecto.

**macOS y Linux**

```sh
./gradlew :client:bootJar
java -jar client/build/libs/sync-client.jar
```

**Windows**

```powershell
.\gradlew.bat :client:bootJar
java -jar .\client\build\libs\sync-client.jar
```

Para distribuir el cliente, copia únicamente `sync-client.jar` a una máquina con Java 21. Cada equipo debe generar su propia identidad. Nunca copies `client.json` ni el directorio privado de otro participante.

## Registro

1. Si recibiste el JAR, ejecuta `java -jar sync-client.jar` desde su directorio. Si ya lo iniciaste al compilar, deja esa terminal abierta.
2. Abre el enlace completo que imprime el cliente. Es privado, funciona en ese equipo y cambia al reiniciar. El panel de administración del servidor tiene otra dirección.
3. Introduce la dirección base del servidor, por ejemplo `https://sync.example.org`, un nombre único en el grupo y la ruta absoluta de una carpeta nueva. Elige una ubicación independiente del repositorio, del perfil y de otros sincronizadores. Si la carpeta contiene archivos compatibles, se compartirán con todo el grupo.
4. Pega el código, confirma el alcance y pulsa **Vincular equipo**. Pide otro código si caducó o ya se utilizó.
5. Compara la huella completa con el administrador. Una vez aprobado el dispositivo, deja el agente activo y comprueba que hay otro equipo conectado al mismo grupo.

El administrador determina el grupo al emitir la invitación. Cada perfil sincroniza una carpeta y todos sus subdirectorios compatibles. Los cambios y borrados se propagan en ambos sentidos.

## Comprobar la sincronización

Crea un archivo de texto con un nombre nuevo en el primer equipo. Comprueba el contenido en el segundo, añade una línea allí y confirma que aparece en el primero. Revisa pendientes, conflictos y omisiones en ambos paneles. Un contador de pendientes a cero por sí solo no confirma la entrega.

Cerrar el navegador deja el agente activo. Si lo lanzaste en la terminal, Ctrl+C lo detiene. Vuelve a ejecutar el mismo JAR con el mismo perfil para reconectar. El JAR por sí solo no instala un servicio de inicio automático.

## Varios perfiles

El perfil predeterminado se guarda en `.sync-client` dentro del directorio personal. Para un segundo grupo, abre otra terminal, elige una carpeta compartida distinta y establece un perfil nuevo antes de arrancar. Usa la misma variable en cada inicio posterior. El puerto automático evita colisiones entre paneles.

```sh
SYNC_CLIENT_HOME="$HOME/.sync-client-proyecto" java -jar client/build/libs/sync-client.jar
```

```powershell
$env:SYNC_CLIENT_HOME = Join-Path $HOME ".sync-client-proyecto"
java -jar .\client\build\libs\sync-client.jar
```

## Conflictos

El cliente conserva las ramas concurrentes en el índice. Las copias alternativas quedan bajo `conflicts` en el perfil. El nombre de su subdirectorio es el SHA-256 de la ruta relativa en UTF-8, con barras `/`. Los JSON de `index` permiten identificar la ruta y las huellas de contenido. Consulta la [regla de selección](protocolo.md#ediciones-simultáneas).

Antes de resolver, respalda todas las variantes fuera de la carpeta compartida. Detén el cliente de ese perfil y prepara el archivo que quieres conservar en la ruta original. Si falta, resolver confirma el borrado. Desde la raíz del repositorio ejecuta lo siguiente con la ruta relativa correcta y el mismo perfil.

```sh
java -jar client/build/libs/sync-client.jar resolve "Documentos/plan.txt"
java -jar client/build/libs/sync-client.jar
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
| Falta la carpeta o el marcador | Comprueba el montaje y restaura la carpeta correcta con su `.sync-root`. No crees un marcador vacío. |

Para revisar el estado usa `java -jar client/build/libs/sync-client.jar status` con el mismo perfil. Consulta [límites y limpieza](limites.md) y [seguridad](../SECURITY.md).
