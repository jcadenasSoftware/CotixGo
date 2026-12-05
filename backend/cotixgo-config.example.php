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
