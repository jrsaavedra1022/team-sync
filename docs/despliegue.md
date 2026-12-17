# Despliegue del relé

## Servidor sin estado (recomendado para pods efímeros)

Con `SYNC_CONFIG` el servidor lee un archivo de solo lectura y **no guarda nada en disco**: ni equipos, ni invitaciones, ni aprobaciones. Un pod que se reinicia, se mueve o pierde su volumen vuelve a funcionar al instante y los clientes se reconectan solos, sin repetir el alta. Los bloques cifrados pasan por el servidor en memoria y se descartan tras el reenvío.

```json
{
  "secret": "<al menos 32 caracteres aleatorios>",
  "maxDevicesPerUser": 3,
  "admin": { "user": "operador", "passwordHash": "<salt:hash>" },
  "groups": [
    {
      "name": "Proyecto",
      "users": [
        { "user": "ana",  "passwordHash": "<salt:hash>" },
        { "user": "luis", "passwordHash": "<salt:hash>" }
      ]
    }
  ],
  "blockedDevices": []
}
```

| Campo | Uso |
| --- | --- |
| secret | Firma los tokens (HMAC). Rotarlo cierra la sesión de todos los equipos. Trátalo como credencial. |
| maxDevicesPerUser | Equipos **conectados a la vez** por usuario, de 1 a 16. Por defecto 3. |
| admin | Cuenta del panel web. Opcional. Sin ella el panel no admite inicio de sesión. |
| groups[].users[] | Un usuario por persona. Minúsculas, números, punto, guion. Único en todo el archivo. |
| users[].epoch | Opcional. Súbelo para invalidar los tokens de ese usuario sin cambiar su contraseña. |
| blockedDevices | Huellas completas de equipos que deben quedar fuera aunque su usuario exista. |

Genera cada usuario con `python3 deploy/team-user.py ana`. Imprime una contraseña aleatoria (se muestra una sola vez, entrégala por un canal privado) y el fragmento JSON para la lista `users`. Con `--ask` eliges tú la contraseña. Genera el `secret` con `openssl rand -hex 32` y el hash del administrador con `deploy/web-hash.py`.

**Altas y bajas.** Para añadir a alguien, agrega su usuario al archivo. Para retirarlo, bórralo. El servidor relee el archivo cada pocos segundos, sin reiniciar. Los equipos de un usuario retirado pierden la conexión en unos 10 segundos y no pueden volver a entrar. Si el archivo nuevo es inválido, se conserva el anterior y se avisa en el registro. Si se filtra una contraseña, cámbiala. Los tokens ya emitidos siguen valiendo mientras exista el usuario, así que sube también su `epoch`.

En este modo `invite`, `approve` y `revoke` responden 409. Una baja desde el panel se perdería al reiniciar, así que la única forma de cambiar permisos es editar el archivo. El panel web solo lista los equipos conectados.

### Kubernetes

Usa una sola réplica con Recreate: la lista de equipos conectados vive en memoria. No necesita PVC. El archivo va en un Secret y el estado temporal en un `emptyDir`. Comprueba antes el contexto y el namespace.

```sh
kubectl config current-context
kubectl kustomize deploy/k8s
```

Crea el Secret con el archivo de configuración. Mantén el archivo fuera de Git.

```sh
kubectl create secret generic team-sync-config --from-file=config.json=./config.json
kubectl apply -k deploy/k8s
kubectl rollout status deployment/team-sync
kubectl port-forward service/team-sync 8787:8787
```

Para cambiar usuarios, actualiza el Secret. El kubelet propaga el cambio al pod en uno o dos minutos y el servidor lo recoge sin reiniciar.

```sh
kubectl create secret generic team-sync-config --from-file=config.json=./config.json \
  --dry-run=client -o yaml | kubectl apply -f -
```

Kustomize usa la imagen publicada en GHCR. Para usar otro registro o versión, modifica `newName` y `newTag` en `deploy/k8s/kustomization.yaml` antes de aplicar.

### Docker

Prepara `./config/config.json` en un directorio privado legible por el UID 10001 del contenedor. Monta el directorio en solo lectura para permitir que el servidor detecte reemplazos atómicos. Guarda solo la configuración en ese directorio. También puedes [descargar el JAR](publicacion.md) o compilar tu imagen con `docker build -t team-sync:0.5.0 .`.

```sh
docker pull ghcr.io/jrsaavedra1022/team-sync-server:0.5.0
docker run -d --name team-sync --restart unless-stopped -p 127.0.0.1:8787:8787 \
  -e SYNC_CONFIG=/etc/team-sync/config.json \
  -v "$PWD/config:/etc/team-sync:ro" ghcr.io/jrsaavedra1022/team-sync-server:0.5.0
```

## Servidor con invitaciones (modo anterior)

Sin `SYNC_CONFIG` el servidor mantiene el registro en `SYNC_SERVER_HOME/registry.json`, con invitaciones de diez minutos y aprobación por huella. Requiere un volumen persistente: si se pierde, ningún cliente puede autenticarse. Los comandos son `invite`, `list`, `approve` y `revoke` (consulta el [README](../README.md#administración-por-terminal)). Para Kubernetes con este modo usa un PVC de 1 GiB, un Secret `team-sync-admin` con `admin.key` y `web.hash`, y las variables `SYNC_ADMIN_FILE`, `SYNC_WEB_USER` y `SYNC_WEB_PASSWORD_HASH`.

## Acceso desde otras redes

Usa un proxy o Ingress HTTPS con certificado válido para Java y soporte de Upgrade a WSS. Reenvía /v1/join, /v1/me, /v1/me/status, /v1/me/activity y /v2/link sin modificar rutas. El panel requiere /, /admin.css, /admin.js, /v1/session, /v1/devices y /v1/invites. Limita las rutas administrativas a redes de confianza cuando sea posible. Limita el tamaño de las solicitudes REST, las conexiones y la frecuencia de llamadas. Desactiva la grabación de cuerpos, cabeceras de autorización, búferes a disco y cachés. Permite tramas de 320 KiB y tiempos de inactividad superiores al ping de 20 segundos. Restringe la red interna entre el proxy y el pod. El Service es ClusterIP y no crea un dominio ni certificados. No deshabilites la validación de TLS.

## Panel e Istio

Usa un dominio exclusivo. Ajusta hosts y gateways en [el ejemplo de VirtualService](../deploy/istio/virtual-service.yaml). El Gateway termina TLS con un certificado válido y el Service recibe HTTP. Aplica el ejemplo solo si dispones de Istio y de un Gateway HTTPS propio. La ruta WebSocket usa un tiempo de espera ilimitado.

En modo sin estado, el usuario y el verificador PBKDF2-SHA256 de 600 000 iteraciones del administrador van en el bloque `admin` del archivo de configuración. En el modo anterior se usan `SYNC_WEB_USER` y `SYNC_WEB_PASSWORD_HASH`. Si omites ambos, el panel rechaza el inicio de sesión. Si defines solo uno, falla el arranque. Reinicia el servidor al cambiar la cuenta del administrador. Nunca publiques un Secret real en Git. El inicio de sesión devuelve una credencial de 30 minutos por pestaña. Se admiten hasta 32 sesiones y ocho fallos de acceso por minuto por servidor. Cierra sesión para invalidar el acceso de la pestaña.

## Registro de actividad

Con `SYNC_ACTIVITY_LOG=true` el servidor escribe por la salida estándar una línea JSON por cada archivo o carpeta creado, cambiado o borrado, con usuario, equipo, grupo, ruta y hora, para recogerla con Loki y verla en Grafana. Un cambio de nombre aparece como borrado y creación.

Al activarlo, el servidor **conoce los nombres de archivos y carpetas** (nunca su contenido); avisa a tu equipo. Lo informa cada cliente, así que solo aparecen los clientes actualizados y no sirve como auditoría inviolable: un cliente modificado podría callar o mentir, y lo pendiente de enviar se pierde si el cliente se cierra.
