# Cambios

## Sin publicar

## 0.6.0

### Sincronización

- La ventana muestra el avance de subida y bajada, la velocidad y el tiempo restante estimado. El porcentaje queda por debajo del 100 % mientras haya archivos pendientes. El cliente confirma que la carpeta está al día cuando los inventarios de los equipos conectados coinciden y los archivos están presentes en disco.
- El receptor adapta las solicitudes de bloques a la conexión. Puede descargar hasta 16 archivos a la vez, con un máximo conjunto de 32 solicitudes pendientes.
- Las descargas de varios bloques fuerzan la escritura en disco cada 4 MiB y al terminar. Tras un corte se verifica el prefijo recibido y se vuelve a pedir lo que falte. La comprobación SHA-256 final se mantiene.
- En Windows, el cliente vuelve a intentar la escritura de `status.json` si otro proceso lo tiene bloqueado. Las transferencias continúan. Las métricas se publican también sin abrir la bandeja.
- Se acelera la sincronización de archivos pequeños. Los nombres admiten hasta 255 caracteres y las rutas hasta 1024, sujetos a los límites del sistema de archivos.

### Instalación y actualización

- La ventana muestra la versión instalada y permite buscar actualizaciones desde el acceso o los ajustes. El cliente verifica el SHA-256 y la versión del nuevo JAR antes de sustituirlo. Si el arranque falla, intenta recuperar la versión anterior.
- Si tu versión aún no incluye **Check for updates**, cierra el cliente y sustituye únicamente `team-sync.jar` con el del ZIP. Conserva el perfil y la carpeta sincronizada. Se requiere Java 21.
- La página de descarga muestra el tamaño y la huella del ZIP generado. Incluye un generador local de credenciales para servidores configurados con `SYNC_CONFIG`.
- El servidor y la carpeta aparecen vacíos en el primer inicio. La ventana se cierra con la X o Esc y permite mostrar la contraseña al escribirla.

## 0.5.1

- Se actualizan ambos módulos a Spring Boot 4.2.1 y Jackson 3.1.9 con Java 21. El servidor incluye Spring Framework 7.1.1, Tomcat 11.0.30 y Log4j API 2.26.1.
- La verificación comprueba las versiones dentro del JAR del servidor y rechaza dependencias duplicadas entre las bibliotecas controladas.

## 0.5.0

- Descargas en GitHub Releases, imagen de servidor en GHCR y web desde main.
- Se corrige el consumo de CPU en pausa y la detección de cambios de mayúsculas en macOS.

- Servidor sin estado: con `SYNC_CONFIG` lee un archivo de solo lectura con grupos y un usuario con contraseña por miembro. No guarda equipos ni invitaciones, así que sirve en pods efímeros. Los tokens se firman con HMAC. Quitar un usuario del archivo corta su acceso sin reiniciar. Límite de equipos conectados por usuario.
- El cliente se registra con usuario y contraseña (CLI y panel local). El modo con invitaciones sigue disponible.
- Las carpetas, también vacías o anidadas, se crean, mueven, renombran y borran en todos los equipos. Hace falta actualizar todos los clientes del grupo.
- Ya no hay archivos excluidos de fábrica. Cada equipo elige sus exclusiones en la ventana.
- Las copias de conflicto quedan junto al archivo y lo borrado por otros se guarda 30 días.
- Un archivo que falla no detiene a los demás y se muestra en la ventana.
- Menos consumo: la carpeta solo se recorre cuando cambia y las carpetas grandes ya se sincronizan.
- En Windows la carpeta se elige con el diálogo del Explorador.
- El cliente se llama ahora team-sync.jar.
- Registro de actividad opcional en el servidor con SYNC_ACTIVITY_LOG=true.
- Sin argumentos el cliente abre el icono de bandeja; el panel en el navegador se pide con `web`.
- Comando `tray`: icono en la bandeja con estado por color y una ventana para registrarse, conectar y desconectar, sin navegador. El panel local incorpora los mismos botones.
- El máximo por archivo pasa a 500 MiB por defecto. El límite, la revisión completa y la limpieza se configuran desde la ventana del icono.
- Nueva prueba `tests/stateless.py` y `deploy/team-user.py` para generar usuarios.
- Los manifiestos de Kubernetes ya no usan PVC.
- Guía para compilar solo el cliente y conectar varios perfiles a un servidor existente.
- El formulario de invitación requiere elegir un grupo explícitamente.
- La demo y las pruebas aíslan las variables de configuración de la instalación local.

## 0.4.0 · 2026-12-16

- Administración web de equipos, invitaciones y sesiones con caducidad.
- ConfigMap, Secret y ejemplo de VirtualService. Compatible con el cliente 0.3.0.

## 0.3.0 · 2026-12-16

- Panel web local, alta de equipos y limpieza configurable del perfil. El arranque sin argumentos abre el servicio local. Para procesos sin interfaz utiliza run.
- Gradle Wrapper, imagen Docker y despliegue de una réplica en Kubernetes.
- Ejemplos genéricos de carpetas y validación del panel. Se mantiene el protocolo v2.

## 0.2.0 · 2026-12-16

- La transferencia usa bloques de 256 KiB y confirma su integridad con SHA-256. El receptor revalida el prefijo después de un corte o reinicio.
- El máximo por cliente pasa de 1 a 100 MiB por defecto. Se configura al arrancar sin recompilar.
- El estado local incluye progreso, omisiones y bytes recuperados. La API del servidor recibe solo contadores agregados.
- WebSocket cambia de /v1/link a /v2/link. Actualiza el relé y todos los clientes durante la misma ventana. REST permanece en /v1.
- Se incorporan licencia MIT, documentación de contribución y pruebas automáticas de transporte e integridad.

## 0.1.0

Piloto de dos aplicaciones con invitación, alta, control de grupos, transferencia de archivos completos y resolución mediante vectores de versión.
