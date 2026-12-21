# Alcance del MVP

El proyecto se implementa en Java 21 con Spring Boot. Syncthing es una referencia de diseño. No se distribuye su código ni se implementa compatibilidad con sus dispositivos.

| Área revisada en Syncthing | Decisión en Team Sync | Consecuencia |
| --- | --- | --- |
| [Planificación de bloques](https://github.com/syncthing/syncthing/blob/main/lib/model/folder_sendrecv.go) | La ventana se ajusta según la conexión, con hasta 24 bloques por objeto, 32 en conjunto y 16 objetos activos. | La memoria por descarga está acotada. Un archivo modificado con otra huella se solicita completo. |
| [Progreso parcial](https://github.com/syncthing/syncthing/blob/main/lib/model/sharedpullerstate.go) | Se verifica un prefijo contiguo con un registro local de huellas. | No se necesita un mapa de huecos ni una cola en el servidor. |
| [Vectores de versión](https://github.com/syncthing/syncthing/blob/main/lib/protocol/vector.go) | Por ruta, cada autor incrementa su contador y se conservan las ramas concurrentes. | El reloj de pared solo ayuda a seleccionar la vista principal entre ediciones concurrentes. Ningún equipo tiene prioridad fija. |
| [API e interfaz](https://github.com/syncthing/syncthing/blob/main/lib/api/api.go) | El panel está incluido en el cliente y solo escucha en loopback. La administración del grupo está en el servidor. | El equipo no necesita aceptar conexiones de otros equipos. |

El tráfico de datos atraviesa el relé. La salida de red del servidor crece con el número de destinatarios. No hay descubrimiento de pares, conexión directa, colas persistentes, fusión del contenido ni distribución entre réplicas. El cliente compara resúmenes y usa avisos del sistema de archivos más revisiones periódicas. Las instantáneas activas ocupan espacio adicional para mantener estable una versión mientras se transmite.

## Seguridad y operación

El relé conoce los grupos, las claves públicas, los participantes, los tiempos y tamaños de mensajes y los contadores agregados. El contenido y las rutas viajan cifrados entre clientes. La aprobación de equipos y la distribución de claves dependen de un administrador de confianza. La revocación impide nuevas transferencias sin borrar copias recibidas. Consulta [seguridad](../SECURITY.md).

El panel local del cliente usa el servidor HTTP del JDK, recursos locales, una clave aleatoria por proceso, comprobaciones de Host y Origin y una política de seguridad de contenido. El navegador guarda la clave en la sesión de la pestaña y quita el fragmento del enlace. Protege el terminal y evita publicar su salida. El panel nunca devuelve el secreto de identidad ni el token del relé.
