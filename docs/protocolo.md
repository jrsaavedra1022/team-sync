# Transferencia y recuperación de Team Sync · protocolo v2

La API REST mantiene grupos y autentica dispositivos. Tras el alta, cada cliente abre una conexión saliente a `/v2/link`. Una conexión WebSocket transporta las tramas ya cifradas por los clientes. El relé verifica la membresía y sustituye el ID de destino por el de origen al reenviar. Si el receptor no está, el emisor volverá a anunciar sus versiones al reconectar. No hay cola de entrega fuera de línea.

## Mensajes

| Tipo | Función |
| --- | --- |
| summary, fetch | Comparar el resumen de versiones y solicitar inventario si difiere. |
| offer | Anunciar una ruta y sus versiones activas sin enviar el contenido. |
| get | Pedir un bloque de una versión identificada por la huella del objeto y un desplazamiento múltiplo de 262144. |
| data | Entregar un bloque, su SHA-256, desplazamiento, longitud total e identificador del objeto. |
| gone | Informar que la versión solicitada ya no está disponible para esa ruta. |

El límite de trama es 320 KiB, incluyendo metadatos y cifrado. El primer bloque permite conocer el tamaño total. El receptor empieza con una ventana objetivo de 12 bloques tras descubrir el tamaño. Cada ocho bloques ajusta ese objetivo entre 8 y 24 según la latencia de la primera respuesta y el ritmo de recepción. Reparte hasta 32 solicitudes entre un máximo de 16 descargas activas. Al incorporarse otras descargas la cuota por archivo puede bajar hasta dos bloques. El flujo depende del orden de WebSocket. Se descartan respuestas fuera de posición o sin solicitud vigente. El contenido se lee por bloques desde una instantánea local inmutable. Los clientes negocian la versión completa por SHA-256, no un parche entre archivos diferentes.

## Ediciones simultáneas

Cada ruta conserva un vector de contadores por autor. Una versión que incorpora los cambios anteriores los sustituye. Si dos equipos editan sin haber recibido el cambio del otro, el cliente conserva las versiones concurrentes. Entre contenidos distintos usa como principal la fecha de modificación más reciente. Ante un empate ordena por identificador de autor y después por SHA-256. Un borrado simultáneo a una edición conserva el archivo y marca un conflicto. Un borrado que ya incorpora la edición la sustituye.

El cliente guarda las alternativas junto al archivo, con `.sync-conflict-` en el nombre. Consulta [cómo revisar y resolver conflictos](cliente.md#conflictos) antes de elegir una copia.

## Estado duradero

1. El cliente valida el tamaño, el desplazamiento, el cifrado autenticado y la huella del bloque. Mantiene los datos en `partial/<sha256>.part` y las huellas de los bloques completos en `partial/<sha256>.sha256`. En descargas de varios bloques se fuerza la escritura a disco cada 16 bloques (4 MiB) y al finalizar. Tras un apagado inesperado puede ser necesario volver a pedir la parte aún sin persistir. El archivo compartido visible sigue intacto.
2. Ante un corte, el siguiente intento relee el prefijo guardado y verifica cada bloque. Descarta la cola desde el primer bloque incompleto o dañado. El primer get usa el desplazamiento validado. Pueden volver a viajar los bloques en tránsito o aún no confirmados.
3. Después del último bloque valida la huella esperada para todo el archivo y mueve el parcial a objects. Si la huella final falla descarta el parcial. Un origen con otra versión usa otro hash y comienza una descarga nueva.
4. La publicación crea un temporal en el directorio de destino y comprueba nuevamente el contenido y la copia local antes del reemplazo atómico. La operación requiere un sistema de archivos compatible. Se conservan el índice de versiones, el diario de publicación y las copias de conflictos.
5. La limpieza automática se detalla en [límites](limites.md). Supervisa el espacio privado. La reserva mínima de 128 MiB no es una cuota. Puede haber hasta 16 descargas simultáneas, datos antiguos, objetos y temporales de publicación en el mismo disco.

## Compatibilidad

Las versiones 0.2, 0.3 y 0.4 usan el protocolo v2. La 0.4 añade el panel del servidor y permite conectar clientes 0.3. Las versiones 0.1 y 0.2 no intercambian tramas entre sí. Detén los clientes, respalda por separado las carpetas de datos y los perfiles privados y actualiza servidor y clientes como un conjunto. El piloto conserva los nombres de los archivos de configuración. Verifica el alta y los permisos con datos de laboratorio antes de migrar. Para volver a 0.1 restaura juntos sus perfiles y JAR y reconcilia manualmente los archivos mayores de 1 MiB.
