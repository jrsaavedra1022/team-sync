# Team Sync · 0.2.0

Dos aplicaciones Spring Boot 3.5.16, sin Syncthing ni ejecutables nativos adicionales. Para ejecutarlas necesitas Java 21. Esta versión es para grupos pequeños de confianza y archivos de prueba. No sustituye una copia de seguridad.

El relé gestiona permisos y reenvía tramas cifradas en memoria. Las copias de archivos se conservan en los clientes. Los cambios usan vectores de versión. En esta versión se necesita el relé para comunicar los equipos.

## Inicio rápido

Desde el repositorio, en macOS o Linux, ejecuta `./build.sh`. En Windows usa `.\mvnw.cmd verify`. La primera compilación descarga Maven y dependencias. Los JAR quedan en `server/target/sync-server.jar` y `client/target/sync-client.jar`. El ZIP de ejecución ya los incluye compilados.

**100 MiB por archivo de forma predeterminada.** Usa `java -Dsync.max-file-mib=250 -jar sync-client.jar run` para cambiar a 250 MiB. Configura ambos extremos. La reanudación por bloques de 256 KiB es automática.

- [Configuración, límites y progreso](docs/limites.md)
- [Protocolo, recuperación y migración](docs/protocolo.md)
- [Guía de contribución](CONTRIBUTING.md) · [Seguridad](SECURITY.md) · [Cambios](CHANGELOG.md)
- [Licencia MIT](LICENSE) para el código propio. Los scripts Maven Wrapper tienen [licencia Apache 2.0](docs/LICENSE-Apache-2.0.txt). Las dependencias mantienen sus licencias respectivas.

**Actualización desde 0.1.0.** Sustituye ambos JAR en la misma ventana. REST sigue bajo /v1 y el proxy debe reenviar WebSocket a /v2/link. No mezcles versiones.

## Probar en Mac en un paso

Extrae el ZIP y abre Terminal en la carpeta de los dos JAR. Comprueba con `java -version` que tienes Java 21. Usa:

```sh
bash demo-mac.command
```

La demo usa el puerto local 18787, genera un grupo y dos clientes ficticios en una carpeta temporal privada, inscribe y aprueba ambos, escribe una petición de Bruno y verifica su copia byte por byte. Después comprueba el camino inverso con un archivo de texto. Muestra las dos rutas. Puedes abrir la carpeta A o B en Bruno con Open Collection. Pulsa Intro en la terminal para detener los tres procesos. La carpeta temporal queda disponible hasta que el sistema la limpie. No guardes información real allí. Para ejecutar y cerrar de inmediato usa `bash demo-mac.command --check`.

## Configuración manual en Mac, Windows o Linux

Los comandos java son iguales en PowerShell y Terminal. Parte de una carpeta que contenga los JAR extraídos. En un servidor las acciones de administración se ejecutan con la misma cuenta y perfil que inició el servidor.

### 1. Iniciar servidor

```sh
java -jar sync-server.jar
```

Deja esa terminal abierta. Escucha en http://127.0.0.1:8787 de forma predeterminada y crea una clave de administración privada. Este modo solo funciona en el equipo local.

### 2. Generar un código por equipo en otra terminal del servidor

```sh
java -jar sync-server.jar invite Bruno-QA
```

El nombre del grupo debe ser exactamente el mismo para los equipos que compartirán datos. Cada código es de un solo uso y caduca en 10 minutos. Entrégalo por un canal privado. Para otro participante repite este paso.

### 3. Unir un cliente

```sh
java -jar sync-client.jar join
```

El asistente pregunta por la URL del servidor, el nombre del equipo, la ruta absoluta de la carpeta y el código. Ejemplos de ruta: `C:\Bruno-Lab` y `/Users/usuario/Bruno-Lab`. Evita variables sin expandir como ~. Para la prueba local usa http://127.0.0.1:8787. Entre equipos usa el dominio HTTPS del servidor.

Elige una carpeta dedicada. Si contiene datos requiere escribir COMPARTIR. Usa una copia de prueba en un solo equipo de origen. Los demás deben empezar con carpetas vacías. No uses directorios administrados por Syncthing, OneDrive u otros sincronizadores, ni raíces solapadas. No elimines el marcador .sync-root. La huella que muestra el cliente es pública. Comunícala al administrador por un canal independiente.

### 4. Aprobar en el servidor

```sh
java -jar sync-server.jar list
java -jar sync-server.jar approve HUELLA_COMPLETA
```

Reemplaza HUELLA_COMPLETA por los 64 caracteres hexadecimales de id. Compara la huella completa, el grupo y el nombre antes de aprobar. Un equipo aprobado recibe acceso de lectura y escritura a todo el grupo.

### 5. Iniciar el cliente en cada equipo

```sh
java -jar sync-client.jar run
```

Si todavía falta la aprobación, el cliente espera. En posteriores arranques basta `java -jar sync-client.jar`. Mantén el proceso abierto. No se instala ningún servicio de inicio automático. Usa Ctrl+C para salir. Al iniciar de nuevo se revisan los cambios pendientes.

### 6. Estado, conflictos y bajas

```sh
java -jar sync-client.jar status
java -jar sync-server.jar list
java -jar sync-server.jar revoke HUELLA_COMPLETA
```

Ejecuta el primer comando en el cliente y los otros en el servidor. El informe del servidor indica conexión y contadores agregados de archivos, peticiones pendientes, conflictos y omisiones. Se actualiza aproximadamente cada 10 segundos y se pierde al apagar el servidor. Cero solicitudes pendientes no prueba que todos hayan recibido una versión. Confirma los bytes en destino. La revocación corta las conexiones futuras de ese registro y su acceso al relé. Las copias anteriores permanecen en los equipos. Una nueva alta requiere perfil y ruta limpios.

Si dos versiones compiten, verás CONFLICTO y la ruta. Las copias se archivan en la carpeta privada conflicts, bajo la huella SHA-256 de la ruta relativa en UTF-8 y el hash del contenido. Los JSON de index indican la ruta legible y los hashes de sus variantes. Conserva una copia externa antes de resolver. Editar la versión principal local y guardarla con contenido nuevo resuelve las ramas conocidas y conserva las copias archivadas. Para elegir el contenido actual sin editar, detén el proceso del perfil y usa:

```sh
java -jar sync-client.jar resolve "Clientes/Consultar.bru"
java -jar sync-client.jar run
```

Usa / en la ruta relativa incluso en Windows. Verifica primero que el archivo elegido exista. Resolver cuando falta confirma el borrado. Un directorio vacío no se sincroniza.

## Dos equipos reales y HTTPS

El cliente exige HTTPS fuera de localhost y usa WSS para los mensajes. En una red real instala primero en un entorno de laboratorio. Opción recomendada: un proxy HTTPS en el mismo host que reenvíe /v1/ y permita Upgrade WebSocket en /v2/link hacia 127.0.0.1:8787. Desactiva captura de cuerpos, caché y almacenamiento de tráfico del proxy. Limita la tasa de solicitudes y el tamaño de los JSON de administración. Mantén /v1/devices y /v1/invites restringidos a administración. Usa certificados de una CA confiable por Java. No desactives la validación TLS.

Otra opción es activar HTTPS directamente con las variables de Spring Boot SERVER_SSL_ENABLED=true, SERVER_SSL_KEY_STORE=file:/ruta/servidor.p12, SERVER_SSL_KEY_STORE_PASSWORD suministrada por un gestor de secretos, SERVER_ADDRESS y SERVER_PORT adecuados. Ajusta SYNC_ADMIN_URL al origen HTTPS del servidor para los comandos de administración. El certificado debe corresponder al dominio. No se configura automáticamente la red ni un certificado público.

## Qué se guarda

- Servidor: por defecto ~/.sync-server. Guarda .lock, admin.key y registry.json con nombres, grupos, claves públicas, identificadores y hashes de credenciales e invitaciones. La aplicación reenvía tramas cifradas en memoria entre pares conectados. No implementa carga de archivos, historial, cola en disco ni copia de la colección. No almacena rutas, manifiestos, hashes de contenido o nombres de archivo en su registro. Los contadores de actividad permanecen en RAM. Para requisitos regulatorios revisa también swap, volcados, proxy y registros del host.
- Cliente: ~/.sync-client contiene su clave privada y credencial en client.json, índice, caché local de contenidos en objects, copias conflictivas, marcador transaccional temporal y el último informe. El histórico local puede crecer. No hay purga automática en este piloto. No compartas ese perfil. Mantén la cuenta y el disco protegidos. En Windows limita las ACL al usuario.
- Variables opcionales: SYNC_SERVER_HOME, SYNC_CLIENT_HOME y SYNC_ADMIN_URL. Usa una ruta privada nueva por perfil. En equipos compartidos nunca apuntes estas variables a una carpeta existente de uso general. Los perfiles POSIX se restringen al propietario. No clones una identidad para tener otro cliente.
- Para ejecutar dos clientes en el mismo Mac usa la demo. En Windows abre una terminal por cliente, con una carpeta de perfil diferente, por ejemplo `$env:SYNC_CLIENT_HOME="$HOME\\sync-perfil-B"` antes de join y run.

## Flujo y límites del piloto

La autoridad de registro es de confianza. Cada cliente genera una identidad X25519. Los pares derivan claves por dirección y grupo con HKDF-SHA256 y protegen las tramas con AES-GCM y un nonce aleatorio. Los encabezados de sincronización y los archivos viajan dentro de la parte cifrada. El relé ve identificadores, tamaños y horarios. Este esquema no proporciona secreto hacia adelante ante robo de las claves estáticas, ni protege contra un administrador malicioso que autorice un equipo adicional. No se ha realizado una auditoría criptográfica. No lo expongas a Internet abierto ni uses secretos o datos de producción.

Todos los intercambios pasan por el relé. Sin servidor o sin un par que conserve la versión actualizada, la entrega espera. Si A ya entregó a B, B puede actualizar a C con A apagado. No hay conexión directa P2P en esta versión. No se necesita abrir puertos entrantes en los clientes.

Una raíz por perfil y grupo. Los clientes agrupan avisos de WatchService, revisan tamaño y fecha periódicamente y vuelven a calcular las huellas cada dos minutos. Cada 15 segundos comparan resúmenes cifrados. Cuando difieren pueden reenviar el inventario de versiones. Los receptores piden solo contenido ausente por SHA-256. La comparación usa vectores de versión. Una edición causal posterior prevalece. En ramas concurrentes se elige la fecha más reciente y luego el ID en orden lexicográfico. Borrado y edición independientes conservan la edición y muestran un conflicto. Las marcas de borrado se conservan para evitar resurrecciones.

Se transmiten bloques de 256 KiB con validación por bloque y del archivo completo. Las rutas mayores de 1.024 caracteres, caracteres incompatibles, enlaces y cambios solo de mayúsculas pueden requerir intervención. Evita más de 64 identidades por historial y árboles grandes. El cliente excluye componentes que empiezan por punto, node_modules y extensiones pem, key, p12, pfx, jks, part y tmp. El resto de los archivos, incluidos los entornos de Bruno, puede contener secretos y se comparte. Revisa el contenido antes de copiarlo. La sincronización propaga eliminaciones y no reemplaza los respaldos. No existe bloqueo compartido para ediciones simultáneas de aplicaciones externas. Usa exclusivamente datos ficticios durante el piloto.

## API del servidor

Los comandos de administración leen admin.key del perfil local. Las rutas de administración requieren Authorization Bearer con esa clave. Los agentes usan credenciales propias. No expongas las claves en scripts ni historiales.

| Operación | Ruta | Datos |
|---|---|---|
| POST | /v1/invites?group=Bruno-QA | Administrador. Entrega code y expires. |
| GET | /v1/devices | Administrador. Lista altas, aprobaciones, conexión e informe. |
| POST | /v1/devices/{id}/approve | Administrador. Aprueba una huella. |
| DELETE | /v1/devices/{id} | Administrador. Retira el dispositivo. |
| POST | /v1/join | Asistente. code, name, publicKey y tokenHash. |
| GET | /v1/me | Cliente. Identidad, grupo y pares activos autorizados. |
| PUT | /v1/me/status | Cliente. Solo contadores agregados. |
| WS | /v2/link | Relé binario autenticado. |

## Compilar y probar desde las fuentes

Requiere JDK 21 y Python 3.11 o posterior para las pruebas de integración. Maven 3.9.11 viene configurado mediante el wrapper. Desde su raíz:

```sh
./build.sh
python3 tests/pilot.py
PILOT_TLS=1 python3 tests/pilot.py
PILOT_TLS=1 PILOT_LARGE=1 python3 tests/pilot.py
```

En Windows puedes compilar con `.\mvnw.cmd verify`. Los ejecutables quedan en server/target y client/target. Python es solo el controlador opcional de las pruebas de integración. La ejecución de ambos JAR requiere únicamente Java. Las pruebas TLS generan un certificado efímero para localhost y un almacén de confianza de laboratorio. El servidor de prueba se destruye al finalizar.
