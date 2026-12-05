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

// Correo (recuperación de contraseña). Por defecto 'outbox' (simulado).
// putenv('COTIXGO_MAIL_DRIVER=smtp');
// putenv('COTIXGO_SMTP_HOST=smtp.hostinger.com');
// putenv('COTIXGO_SMTP_PORT=465');
// putenv('COTIXGO_SMTP_SECURE=ssl');
// putenv('COTIXGO_SMTP_USER=REEMPLAZAR_BUZON');
// putenv('COTIXGO_SMTP_PASS=REEMPLAZAR_PASSWORD_BUZON');
// putenv('COTIXGO_MAIL_FROM=REEMPLAZAR_BUZON');
// putenv('COTIXGO_MAIL_FROMNAME=CotixGo');
// putenv('COTIXGO_PHPMAILER_AUTOLOAD=/home/USUARIO/vendor/autoload.php');
