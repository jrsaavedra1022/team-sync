#!/bin/bash
# Dos perfiles de prueba, sin reutilizar las carpetas reales del usuario.
set -eu
cd "$(dirname "$0")"
S=sync-server.jar
C=sync-client.jar
if [ ! -f "$S" ]; then S=server/target/sync-server.jar; C=client/target/sync-client.jar; fi
umask 077
lab=$(mktemp -d "${TMPDIR:-/tmp}/sync-java.XXXXXX")
echo "Laboratorio de prueba local: $lab"
export SYNC_SERVER_HOME="$lab/control"
export SYNC_ADMIN_URL=http://127.0.0.1:18787
j=(java -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xmx64m -jar)
pids=()
cleanup() {
  trap - EXIT INT TERM
  for i in "${pids[@]}"; do kill "$i" 2>/dev/null || true; done
  wait || true
}
trap cleanup EXIT
trap 'exit 130' INT TERM
"${j[@]}" "$S" --server.address=127.0.0.1 --server.port=18787 > "$lab/server.log" 2>&1 &
pids+=("$!")
for n in {1..40}; do
  if grep -q 'Servidor activo' "$lab/server.log"; then break; fi
  sleep .5
done
grep -q 'Servidor activo' "$lab/server.log" || { echo "Revisa Java 21 y que el puerto 18787 esté libre."; exit 1; }
for id in A B; do
  export SYNC_CLIENT_HOME="$lab/perfil-$id"
  code=$("${j[@]}" "$S" invite Laboratorio)
  printf '%s\n' "$SYNC_ADMIN_URL" "$id" "$lab/$id" "$code" | "${j[@]}" "$C" join > "$lab/alta-$id.log"
  fingerprint=$(sed -n 's/^Huella: //p' "$lab/alta-$id.log")
  "${j[@]}" "$S" approve "$fingerprint" >/dev/null
  "${j[@]}" "$C" run > "$lab/$id.log" 2>&1 &
  pids+=("$!")
done
wait_file(){
  for n in {1..90}; do
    if [ -f "$1" ] && grep -q "$2" "$1"; then return; fi
    sleep .5
  done
  echo "No hubo confirmación. Revisa los registros en $lab"
  exit 1
}
echo '{"version":"1","name":"Demo local","type":"collection"}' > "$lab/A/bruno.json"
printf 'meta {\n  name: Desde A\n  type: http\n  seq: 1\n}\n\nget {\n  url: https://example.com/\n  body: none\n  auth: none\n}\n' > "$lab/A/prueba.bru"
wait_file "$lab/B/prueba.bru" 'Desde A'
cmp "$lab/A/prueba.bru" "$lab/B/prueba.bru"
echo "A -> B verificado"
echo "Recibido desde B" > "$lab/B/confirmacion.txt"
wait_file "$lab/A/confirmacion.txt" 'Recibido desde B'
cmp "$lab/A/confirmacion.txt" "$lab/B/confirmacion.txt"
echo "B -> A verificado"
echo "Carpetas: $lab/A y $lab/B"
if [ "${1:-}" != "--check" ]; then
  echo "Prueba solo con datos ficticios. Pulsa Intro para cerrar los tres procesos."
  read -r answer || true
fi
