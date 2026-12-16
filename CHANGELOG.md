# Cambios

## Próxima versión

- Servidor sin estado: con `SYNC_CONFIG` lee un archivo de solo lectura con grupos y un usuario con contraseña por miembro. No guarda equipos ni invitaciones, así que sirve en pods efímeros. Los tokens se firman con HMAC. Quitar un usuario del archivo corta su acceso sin reiniciar. Límite de equipos conectados por usuario.
- El cliente se registra con usuario y contraseña (CLI y panel local). El modo con invitaciones sigue disponible.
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
