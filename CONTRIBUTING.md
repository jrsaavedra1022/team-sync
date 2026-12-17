# Contribuir a Team Sync

1. Revisa el alcance y describe un caso reproducible sin archivos reales. Para incidentes sensibles sigue [SECURITY.md](SECURITY.md).
2. Parte de main y usa una rama corta por cambio. Mantén separados el protocolo, el almacenamiento y la presentación. Haz commits acotados con el motivo del cambio.
3. Usa JDK 21 y el wrapper de Gradle incluido. Para las pruebas entre procesos instala Python 3.11 o superior y deja libres al menos 600 MiB. Ejecuta las pruebas desde la raíz con perfiles temporales.
4. Formatea Java con google-java-format 1.25.2, estilo predeterminado. Respeta .editorconfig. Evita dependencias nuevas si el JDK cubre la necesidad. Documenta su licencia y justificación si añades una.
5. Incluye una prueba que falle antes de una corrección. Para cambios de transporte cubre duplicados, cortes, límites, archivos vacíos, contraseñas ausentes en los registros y datos dañados. No rebajes los controles de integridad para hacer pasar pruebas.
6. Conserva la compatibilidad con los perfiles de disco. Si cambia el formato o el protocolo, documenta la migración y cómo volver atrás. Actualiza README y CHANGELOG.
7. Abre un PR con el resultado de las pruebas y riesgos de regresión. Revisa la privacidad de los registros. Las contribuciones al código del proyecto se distribuyen bajo la licencia MIT del repositorio.

Consulta la [guía de publicación](docs/publicacion.md) para crear una versión y actualizar el sitio.

## Validación local en Bash

```sh
./gradlew build
python3 tests/panel.py
PILOT_TLS=1 python3 tests/pilot.py
PILOT_TLS=1 PILOT_LARGE=1 python3 tests/pilot.py
git diff --check
```

En Windows ejecuta `.\gradlew.bat build` y establece las variables en PowerShell antes de ejecutar Python. La prueba grande genera datos aleatorios, detiene por la fuerza únicamente el servidor hijo del laboratorio, lo reinicia y compara el desplazamiento y la huella final. Nunca apunta a un servidor compartido. Ejecuta sin optimizaciones de Python para conservar las aserciones.

## Documentación y privacidad

- Documenta los cambios de configuración en el README y en la guía del componente. Comprueba comandos, requisitos, rutas relativas y valores predeterminados desde un clon limpio.
- Usa dominios de ejemplo, nombres ficticios y perfiles temporales. Mantén las guías de un entorno concreto fuera del repositorio. Nunca adjuntes archivos sincronizados, verificadores de contraseña, códigos ni capturas con datos reales.
- Antes de publicar, revisa `git diff --cached --check` y `git diff --cached`. Revisa también los archivos nuevos con `git status --short`.

## Invariantes

- El relé no persiste mensajes, archivos, manifiestos ni rutas. No registrar códigos, credenciales ni cuerpos.
- Las tramas están acotadas independientemente del tamaño del archivo. No leer archivos de usuario completos en memoria.
- No publicar parciales. Antes de mover un archivo comprobar la ruta, la versión local y el hash esperado. Mantener la última copia válida si falla la escritura.
- El cliente solo solicita objetos referenciados por las versiones activas. Los objetos de la caché histórica no son un catálogo público.
