<?php

declare(strict_types=1);

/**
 * Plantilla de configuración privada de la API CotixGo.
 *
 * Copiar como cotixgo-config.php un nivel por encima de src/:
 *   - local:    backend/cotixgo-config.php
 *   - hosting:  <raiz-del-sitio>/cotixgo-config.php (junto a public_html/)
 *
 * NUNCA versionar el archivo real: está excluido en .gitignore.
 * bootstrap.php lo carga automáticamente si existe.
 */

putenv('COTIXGO_DB_DSN=mysql:host=127.0.0.1;dbname=REEMPLAZAR_DB;charset=utf8mb4');
putenv('COTIXGO_DB_USER=REEMPLAZAR_USUARIO');
putenv('COTIXGO_DB_PASS=REEMPLAZAR_PASSWORD');

// Entorno lógico: production | dev | test. Cualquier otro valor (o su
// ausencia) se trata como producción — los drivers de correo simulados
// (outbox, test-fail) solo existen fuera de producción.
putenv('COTIXGO_ENV=production');

// Recuperación de contraseña — OBLIGATORIO para que el servicio opere.
// Secreto del HMAC-SHA-256 de los códigos de un solo uso Y origen de la
// clave de cifrado de la cola de correo (mail_queue viaja cifrada); sin él
// (o con menos de 16 caracteres) /auth/recover y /auth/reset responden
// RECOVERY_UNAVAILABLE y jamás se persiste un código con hash sin clave.
// Generar: php -r "echo bin2hex(random_bytes(32));"
// putenv('COTIXGO_RECOVERY_PEPPER=REEMPLAZAR_CON_64_HEX');

// Correo (recuperación de contraseña). 'auto' detecta smtp si hay
// credenciales; 'outbox' es simulado y queda prohibido en producción.
// putenv('COTIXGO_MAIL_DRIVER=smtp');
// putenv('COTIXGO_SMTP_HOST=smtp.hostinger.com');
// putenv('COTIXGO_SMTP_PORT=465');
// putenv('COTIXGO_SMTP_SECURE=ssl');
// putenv('COTIXGO_SMTP_USER=REEMPLAZAR_BUZON');
// putenv('COTIXGO_SMTP_PASS=REEMPLAZAR_PASSWORD_BUZON');
// putenv('COTIXGO_MAIL_FROM=REEMPLAZAR_BUZON');
// putenv('COTIXGO_MAIL_FROMNAME=CotixGo');
// putenv('COTIXGO_PHPMAILER_AUTOLOAD=/home/USUARIO/vendor/autoload.php');

// Cola de correo (entrega asíncrona — el transporte no corre dentro de la
// solicitud HTTP). Drenaje: post-respuesta cuando el SAPI lo permite +
// worker por cron de hPanel (tools/mail_worker.php). Entrega AL MENOS UNA
// VEZ: SMTP no tiene idempotencia; si el worker muere tras la aceptación
// y antes de marcar 'sent', el reintento reenvía el MISMO correo (mismo
// código y Message-ID — nunca un código nuevo). Valores por defecto:
// putenv('COTIXGO_MAILQ_MAX_ATTEMPTS=4');     // fallos antes de dead + invalidar el código
// putenv('COTIXGO_MAILQ_RETRY_SECONDS=300');  // espera entre reintentos
// putenv('COTIXGO_MAILQ_BATCH=25');           // correos por pasada del worker
