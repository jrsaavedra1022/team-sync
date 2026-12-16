# Seguridad del piloto

Team Sync está pensado para grupos pequeños de confianza. No ha pasado una auditoría externa. No lo expongas a Internet sin controles de acceso, limitación de tráfico y revisión de seguridad. Trata a cada participante autorizado como escritor de la carpeta completa.

Si encuentras un problema, usa el canal privado de seguridad del repositorio si está disponible. En otro caso contacta a los mantenedores por un canal privado. Incluye versión, plataforma, impacto y una reproducción mínima sin datos reales. No publiques claves, archivos de perfil, rutas privadas, códigos ni tokens. Evita usar incidentes de seguridad como ejemplos en issues públicos.

Si un equipo se pierde, revoca su ID, retira el acceso a la red y rota los secretos a los que tuviera acceso. La revocación no retira las copias ya entregadas. Si se compromete la clave de administración, aísla el servidor antes de reemplazarla y revisa altas y aprobaciones.

Los clientes confían en el administrador para recibir el directorio de claves públicas. La confidencialidad del contenido en el relé no protege frente a un administrador que agregue un cliente bajo su control. Las claves de identidad son persistentes y no proporcionan secreto hacia adelante por archivo. Protege las carpetas de perfil con cifrado de disco y permisos de usuario. El protocolo no resuelve ataques de escritores maliciosos ni garantiza protección contra cambios simultáneos de rutas locales por procesos hostiles.
