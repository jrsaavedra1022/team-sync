# Límite por archivo y recuperación

El valor predeterminado es **500 MiB** (524 288 000 bytes). Un archivo de exactamente ese tamaño ocupa 2000 bloques de 256 KiB. La cifra se aplica a cada archivo en cada cliente, no a la suma de una carpeta. El tamaño del bloque forma parte del protocolo y no cambia al subir el máximo.

## Configurar en un cliente

Con el icono de bandeja, abre la ruedita y **Advanced**. El valor guardado queda en `settings.json` del perfil y tiene prioridad sobre las variables de arranque. Ahí mismo se cambian la revisión completa de la carpeta y la limpieza automática.

Con el agente detenido, usa una de estas variantes desde la carpeta de los JAR. No se necesita repetir el registro. Ejemplo para 250 MiB:

**Cualquier sistema con Java 21**

```sh
java -Dsync.max-file-mib=250 -jar team-sync.jar run
```

**Bash o zsh**

```sh
SYNC_MAX_FILE_MIB=250 java -jar team-sync.jar run
```

**PowerShell**

```powershell
$env:SYNC_MAX_FILE_MIB = "250"
java -jar team-sync.jar run
```

Se permiten enteros del 1 al 4096. La propiedad JVM tiene prioridad sobre la variable de entorno. Ambas se leen al arrancar. En un servicio, guarda la variable en su configuración para que persista en el siguiente arranque. Si no se proporciona ninguna se aplican 500 MiB. Un valor inválido impide iniciar el cliente. El relé no necesita conocer el límite ni tener espacio para toda la transferencia.

Para enviar 250 MiB configura al menos ese valor en ambos equipos. Si el emisor omite un archivo sobre el máximo, no anuncia esa versión. Si el receptor tiene un límite inferior, puede recibir la primera trama con el tamaño total y rechazar la descarga sin publicar el contenido. Un archivo omitido no ordena eliminar la copia anterior en los otros participantes.

## Comprobar el progreso

Ejecuta `java -jar team-sync.jar status` desde otra terminal con el mismo perfil. Los contadores se actualizan aproximadamente cada tres segundos cuando hay conexión. El informe local puede ser anterior al último corte. La consulta de pares requiere el servidor disponible.

| Campo local | Interpretación |
| --- | --- |
| maxFileMiB | Máximo del proceso que escribió el informe. |
| skippedLocal, skippedRemote | Rutas omitidas por los límites. |
| transfers | Transferencias activas con ruta, bytes verificados y tamaño total. -1 indica que aún no llegó la primera trama. |
| blocksReceived | Bloques aceptados durante el proceso actual. |
| resumedBytes | Suma de los desplazamientos que se retomaron desde disco en este proceso. No equivale al porcentaje global. |
| pendingRequests | Objetos pendientes, incluidas descargas activas. |

### Velocidad y tiempo restante

El cliente calcula la velocidad de datos útiles por sentido sin hacer pruebas de red adicionales. En `status.json`, `transferMetrics` incluye los siguientes valores.

| Campo | Interpretación |
| --- | --- |
| `downloadBytesPerSecond`, `uploadBytesPerSecond` | Bytes por segundo suavizados, medidos con reloj monotónico. Tras tres segundos sin tráfico la velocidad vuelve a cero. |
| `downloadEtaSeconds`, `uploadEtaSeconds` | Segundos estimados para los bytes conocidos. El valor −1 indica que falta información y 0 que no quedan bytes conocidos. |
| `windowBlocks`, `inFlightBlocks` | Mayor ventana objetivo entre las descargas activas y número total de bloques solicitados pendientes de respuesta. |

La bandeja muestra una estimación solo cuando hay datos suficientes. La subida contempla los archivos que otros equipos ya solicitaron. Pueden llegar nuevas solicitudes. La estimación excluye la verificación final y la confirmación entre equipos. Comprueba `progress.inSync` para verificar la convergencia.

Ante un corte de red deja el cliente encendido. Si cerraste la aplicación, vuelve a iniciarla con el mismo SYNC_CLIENT_HOME y la misma carpeta. No borres partial, objects ni el índice. Cuando haya un par conectado que conserve la misma versión, el cliente verifica los bloques guardados y pide el primero que falte. Si cambia el contenido, se descarga la versión nueva desde cero. El servidor no puede entregar una copia cuando nadie la conserva en línea.

Si se agota el disco, libera espacio fuera de los perfiles y revisa el estado antes de volver a iniciar. El cliente guarda instantáneas locales y puede necesitar varias veces el tamaño del archivo. No uses la misma raíz en dos sincronizadores.

## Limpieza automática

Al iniciar el agente y cada SYNC_CLEANUP_MINUTES (60 por defecto) se examina exclusivamente el perfil privado. El proceso se ejecuta entre mensajes. Los ajustes del panel se guardan en retention.json y se aplican en el siguiente ciclo del agente, incluso durante reintentos de conexión. El contador reclaimedBytes muestra los bytes retirados desde el arranque.

- SYNC_PARTIAL_HOURS conserva por defecto 72 horas los pares .part y .sha256. Ambos deben ser antiguos según su última modificación. Un parcial caducado se vuelve a descargar si se necesita.
- SYNC_CACHE_HOURS permite eliminar objetos con más de 24 horas desde su última modificación cuando ya no están referenciados. Una versión antigua puede retirarse en la primera revisión tras quedar sin referencias. No equivale a mantener un historial durante 24 horas tras cada borrado.
- Las horas admiten valores enteros entre 0 y 87600. Cero desactiva esa categoría. El intervalo admite de 1 a 1440 minutos.

Se protegen todas las ramas del índice, las solicitudes y transferencias vigentes. La limpieza se omite con un diario de publicación pendiente. No se recorren carpetas compartidas ni se retiran conflictos, archivos ajenos, índices o marcadores de borrado. No es una cuota total de disco. Para volver a los valores de entorno, detén el cliente y mueve retention.json fuera del perfil.
