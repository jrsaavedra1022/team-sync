"""Emit only the salted PBKDF2 verifier for the server's Secret."""
import getpass
import hashlib
import secrets
import sys

password = getpass.getpass("Contraseña del panel: ")
if not 12 <= len(password) <= 256 or password != getpass.getpass("Confirmar: "):
    sys.exit("Usa de 12 a 256 caracteres y repite el mismo valor.")
salt = secrets.token_bytes(16)
digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 600000)
print(salt.hex() + ":" + digest.hex(), end="")
