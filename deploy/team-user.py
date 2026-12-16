"""Genera un usuario para el archivo de configuración del servidor.

Uso: python3 deploy/team-user.py ana
Imprime en stderr una contraseña aleatoria (entrégala al miembro por un canal privado)
y en stdout el fragmento JSON que se añade a la lista "users" del grupo.
Con --ask escribe la contraseña a mano en lugar de generarla.
"""
import getpass
import hashlib
import json
import re
import secrets
import sys

args = [a for a in sys.argv[1:] if not a.startswith("--")]
if len(args) != 1 or not re.fullmatch(r"[a-z0-9][a-z0-9._-]{0,31}", args[0]):
    sys.exit("Uso: team-user.py usuario [--ask]  (minúsculas, números, punto, guion)")
if "--ask" in sys.argv:
    password = getpass.getpass("Contraseña: ")
    if not 12 <= len(password) <= 256 or password != getpass.getpass("Confirmar: "):
        sys.exit("Usa de 12 a 256 caracteres y repite el mismo valor.")
else:
    password = secrets.token_urlsafe(18)
    print(f"Contraseña de {args[0]} (se muestra una sola vez): {password}", file=sys.stderr)
salt = secrets.token_bytes(16)
digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 600000)
print(json.dumps({"user": args[0], "passwordHash": salt.hex() + ":" + digest.hex()}, indent=2))
