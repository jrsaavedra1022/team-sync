#!/bin/bash
# Dos perfiles de prueba, sin reutilizar las carpetas reales del usuario.
set -eu
cd "$(dirname "$0")"
S=sync-server.jar
C=sync-client.jar
if [ ! -f "$S" ]; then S=server/build/libs/sync-server.jar; C=client/build/libs/sync-client.jar; fi
# Avoid reusing an operator's key, web credentials, TLS settings or profile.
for key in "${!SYNC_@}" "${!SERVER_@}"; do unset "$key"; done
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
  fingerprint=$(sed -n 's/^Fingerprint: //p' "$lab/alta-$id.log")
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
echo "Desde A" > "$lab/A/prueba.txt"
wait_file "$lab/B/prueba.txt" 'Desde A'
cmp "$lab/A/prueba.txt" "$lab/B/prueba.txt"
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
