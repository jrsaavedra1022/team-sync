# Despliegue del relé

## Docker

Compila desde la raíz con `docker build -t team-sync:0.4.0 .`. Usa Java 21 y el wrapper de Gradle. El contenedor se ejecuta con UID 10001.

```sh
export SYNC_WEB_USER=operador
export SYNC_WEB_PASSWORD_HASH
SYNC_WEB_PASSWORD_HASH="$(python3 deploy/web-hash.py)" && \
  docker run -d --name team-sync --restart unless-stopped -e SYNC_WEB_USER -e SYNC_WEB_PASSWORD_HASH -p 127.0.0.1:8787:8787 -v team-sync-registry:/data team-sync:0.4.0
docker exec team-sync java -jar /app/server.jar invite Proyecto
docker exec team-sync java -jar /app/server.jar list
docker exec team-sync java -jar /app/server.jar approve HUELLA
```

Si cambias SERVER_PORT ajusta también SYNC_ADMIN_URL y los puertos del contenedor y del Service.

## Kubernetes

Usa una sola réplica con Recreate. El directorio de equipos es local y las sesiones WebSocket residen en ese proceso. El PVC conserva el registro tras recrear el pod. Necesitas una StorageClass predeterminada con bloqueo y renombrado atómico, y permiso de escritura para el grupo 10001. El Secret contiene una clave administrativa de 32 caracteres, ajena al ConfigMap y a Git.

Carga la imagen en tu clúster de desarrollo o cambia newName en deploy/k8s/kustomization.yaml por la ruta publicada en tu registro. Comprueba antes el contexto y namespace. Crea el Secret una sola vez. Para los siguientes comandos usa Bash, Python 3, OpenSSL y kubectl. Primero revisa los recursos con Kustomize y confirma que la referencia de imagen es correcta.

```sh
kubectl config current-context
kubectl kustomize deploy/k8s
```

Cuando hayas verificado el contexto y la imagen, ejecuta este bloque en una terminal. Si falla la creación del Secret, resuelve el error antes de desplegar.

```sh
(
set -eu
umask 077
dir=$(mktemp -d)
trap 'rm -f "$dir/admin.key" "$dir/web.hash" && rmdir "$dir"' EXIT
openssl rand -hex 16 > "$dir/admin.key"
python3 deploy/web-hash.py > "$dir/web.hash"
kubectl create secret generic team-sync-admin --from-file="$dir/admin.key" --from-file="$dir/web.hash"
)
```

Después de crear el Secret, aplica los recursos. Sustituye HUELLA por el identificador que hayas cotejado con el propietario del equipo.

```sh
kubectl apply -k deploy/k8s
kubectl rollout status deployment/team-sync
kubectl exec deployment/team-sync -- java -jar /app/server.jar invite Proyecto
kubectl exec deployment/team-sync -- java -jar /app/server.jar list
kubectl exec deployment/team-sync -- java -jar /app/server.jar approve HUELLA
kubectl port-forward service/team-sync 8787:8787
```

El último comando permite probar desde ese ordenador en http://127.0.0.1:8787. Para cambios de configuración reinicia el Deployment después de aplicar. Al rotar la clave reemplaza el Secret y reinicia el pod para que la CLI y el proceso usen la misma versión. Restringe RBAC y acceso al volumen. Al retirar el piloto conserva el registro si vas a reutilizar los perfiles.

## Acceso desde otras redes

Usa un proxy o Ingress HTTPS con certificado válido para Java y soporte de Upgrade a WSS. Reenvía /v1/join, /v1/me, /v1/me/status y /v2/link sin modificar rutas. El panel requiere /, /admin.css, /admin.js, /v1/session, /v1/devices y /v1/invites. Limita las rutas administrativas a redes de confianza cuando sea posible. Limita el tamaño de las solicitudes REST, las conexiones y la frecuencia de llamadas. Desactiva la grabación de cuerpos, cabeceras de autorización, búferes a disco y cachés. Permite tramas de 320 KiB y tiempos de inactividad superiores al ping de 20 segundos. Restringe la red interna entre el proxy y el pod. El Service es ClusterIP y no crea un dominio ni certificados. No deshabilites la validación de TLS.

## Panel e Istio

Usa un dominio exclusivo. Ajusta hosts y gateways en [el ejemplo de VirtualService](../deploy/istio/virtual-service.yaml). El Gateway termina TLS con un certificado válido y el Service recibe HTTP. Aplica el ejemplo solo si dispones de Istio y de un Gateway HTTPS propio. La ruta WebSocket usa un tiempo de espera ilimitado.

El usuario se configura en el ConfigMap y el verificador PBKDF2-SHA256 de 600 000 iteraciones en el Secret. Si omites ambas variables, el servidor permite administrar por CLI y rechaza el inicio de sesión web. Si defines solo una, falla el arranque. Elige tu propio usuario antes de desplegar. Si ya tienes un Secret con admin.key, conserva ese valor y añade únicamente web.hash. Reinicia el Deployment al rotar. Nunca publiques un Secret real en Git. El inicio de sesión devuelve una credencial de 30 minutos por pestaña. Se admiten hasta 32 sesiones y ocho fallos de acceso por minuto por servidor. Cierra sesión para invalidar el acceso de la pestaña.
