# Seguridad de Team Sync

Team Sync está pensado para grupos pequeños de confianza. No ha pasado una auditoría externa. No lo expongas a Internet sin controles de acceso, limitación de tráfico y revisión de seguridad. Trata a cada participante autorizado como escritor de la carpeta completa.

Si encuentras un problema, usa el canal privado de seguridad del repositorio si está disponible. En otro caso contacta a los mantenedores por un canal privado. Incluye versión, plataforma, impacto y una reproducción mínima sin datos reales. No publiques claves, archivos de perfil, rutas privadas, códigos ni tokens. Evita usar incidentes de seguridad como ejemplos en issues públicos.

Si un equipo se pierde, revoca su ID, retira el acceso a la red y rota los secretos a los que tuviera acceso. La revocación no retira las copias ya entregadas. Si se compromete la clave de administración, aísla el servidor antes de reemplazarla y revisa altas y aprobaciones.

Los clientes confían en el administrador para recibir el directorio de claves públicas. La confidencialidad del contenido en el relé no protege frente a un administrador que agregue un cliente bajo su control. Las claves de identidad son persistentes y no proporcionan secreto hacia adelante por archivo. Protege las carpetas de perfil con cifrado de disco y permisos de usuario. El protocolo no resuelve ataques de escritores maliciosos ni garantiza protección contra cambios simultáneos de rutas locales por procesos hostiles.

## Modo sin estado

Con usuario y contraseña no hay aprobación por huella: quien tenga una contraseña válida entra en el grupo con permiso de escribir y borrar. Usa una contraseña por persona, entrégala por un canal privado y retira al usuario del archivo si se filtra. El `secret` del archivo permite fabricar tokens válidos: guárdalo en un Secret, fuera de Git, con acceso restringido, y rótalo si se compromete (esto cierra todas las sesiones). El servidor limita los intentos de alta fallidos, pero no sustituye un proxy con limitación de tráfico. Retirar un usuario no borra las copias que sus equipos ya recibieron.

## Perfiles, copias y registros

- Usa una carpeta vacía y dedicada. Mantén el directorio de perfil fuera de la carpeta compartida y del repositorio. Para incorporar otro equipo crea una identidad nueva.
- Protege el enlace privado que el cliente imprime al arrancar. Los registros pueden incluir rutas locales. Comparte solo fragmentos revisados.
- Guarda el verificador de la contraseña web y la clave de la CLI por separado. Si cambias la contraseña, reinicia el servidor para invalidar las sesiones web. Consulta [despliegue](docs/despliegue.md).
- Conserva una copia independiente de los datos. El registro del servidor no permite reconstruir los archivos compartidos.

## Dependencias del servidor

Compila con JDK 21 y comprueba el artefacto que se distribuye.

```sh
./gradlew :server:bootJar
python3 tests/server_dependencies.py
trivy rootfs --scanners vuln --pkg-types library server/build/libs
```

La prueba de versiones también se ejecuta en Actions. Examina las bibliotecas de `BOOT-INF/lib` y evita regresar a versiones anteriores a la base probada. No detecta avisos nuevos. Revisa periódicamente los avisos de los proveedores y actualiza la plataforma de Spring Boot y la prueba en el mismo cambio.

Verifica la cobertura del escáner antes de interpretar el resultado. Compara su inventario con `jar tf server/build/libs/sync-server.jar` y con `./gradlew :server:dependencies --configuration runtimeClasspath`. Si faltan bibliotecas, contrasta sus coordenadas Maven y versiones con una segunda fuente. El sistema operativo de la imagen y el JRE requieren una revisión independiente.
