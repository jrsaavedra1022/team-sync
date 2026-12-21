# Cambios

## Sin publicar

- El cliente ajusta las solicitudes de bloques a la conexión y agrupa las sincronizaciones a disco cada 4 MiB en archivos de varios bloques. Al reanudar verifica el prefijo recibido.
- La bandeja muestra el tiempo estimado de subida y bajada. Las métricas también están en `status.json` sin necesidad de abrir la ventana.

- La subida muestra el avance de cada archivo por bloques solicitados. Los porcentajes pendientes se limitan al 99 % y la velocidad se expresa en KiB/s o MiB/s.
- El cliente vuelve a intentar la escritura de `status.json` si Windows bloquea el archivo. La transferencia sigue activa. Los archivos omitidos o con problemas impiden confirmar que todo está sincronizado.

- **"Al día" ya no es un aviso falso.** El cliente solo dice "Your folder is in sync." cuando cada equipo conectado confirma que tiene la misma lista de archivos, no queda nada pendiente y todo lo que la lista da por existente está en el disco. Mientras tanto muestra "Checking…" o "Syncing…", y si no logra confirmarlo dice con cuántos equipos. **Sync now** se queda en "Syncing…" hasta terminar de verdad y cierra con el resultado real.
- Tras una reconexión, un equipo que acaba de terminar una tanda de descargas comprueba enseguida con los demás si le falta algo, en vez de esperar casi medio minuto.
- La barra de avance tiene una fila para recibir y otra para enviar, con "X/N", porcentaje y velocidad, y solo avanza, no retrocede.
- Los textos bajo la barra y bajo **Check for updates** quedan centrados.
- **Actualización desde el cliente.** En Ajustes, **Check for updates** consulta la última versión publicada en GitHub. Con **Update** descarga el jar, comprueba su SHA-256 y su versión, cierra el programa y lo abre otra vez con la versión nueva. Muestra el avance con una barra y el porcentaje real, y la ventana se abre sola al volver. Si la nueva no arranca, vuelve a la anterior. También se puede buscar desde la pantalla de acceso, sin iniciar sesión, y con `java -jar team-sync.jar update`.
- La ventana muestra una barra de avance con el número de archivos y la velocidad de bajada y subida mientras sincroniza, y "Your folder is in sync." al terminar.
- Sincronizar muchos archivos pequeños es más rápido: los archivos de un solo bloque no esperan al disco, la comprobación de la carpeta y del espacio libre se hace una vez por segundo y se descargan hasta 16 archivos a la vez.
- La versión del cliente aparece abajo a la izquierda, también en la pantalla de acceso.
- La ventana ya no se cierra al hacer clic fuera: se cierra con la X de arriba a la derecha o con Esc.
- El servidor y la carpeta salen vacíos la primera vez, sin valores por defecto.
- La página de descarga incluye una sección para crear tu usuario y contraseña y obtener el fragmento que va en la configuración del servidor. El cálculo se hace en el navegador.
- Los nombres de archivo y carpeta pueden tener hasta 255 caracteres (antes 240), el máximo que admiten los sistemas de archivos, y la ruta completa hasta 1024.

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
