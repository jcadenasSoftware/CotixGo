# CotixGo Backend

API REST en PHP sobre MySQL, desplegada en Hostinger, conforme a `docs/05-arquitectura-y-tecnologias.md`.

## Estado actual (F8, desarrollo local)

PHP puro sin framework ni Composer (elección técnica registrada en `docs/05` §5.1):

- `public/` — docroot público; `index.php` enruta `GET /health`, `POST /auth/register`, `POST /auth/login`, `POST /auth/recover`, `POST /sync/push`, `GET /sync/pull` y los canales binarios autenticados `POST/GET /photos/upload|download` y `POST/GET /logos/upload|download` (contrato: `shared/contracts/openapi.yaml`).
- `src/` — `bootstrap.php` (PDO, JSON, auth por token bearer), `domain.php` (transiciones y derivaciones: Cotización, Trabajo, Informe, Cuenta de Cobro, Consolidado, Pagos/ajustes/Reembolsos, Inventario y Compras; numeración oficial `COT`/`TR`/`INF`/`CC`/`CONS`/`COM`), `auth.php`, `sync.php` (push/pull con idempotencia, conflictos y validaciones financieras/de inventario atómicas).
- `migrations/` — scripts versionados `NNN_*.sql` aplicados por `tools/migrate.php` (tabla de control `schema_migrations`).
- `tests/e2e.php` — verificación end-to-end del API con datos sintéticos; `tests/race.php` + `race_worker.php` — concurrencia determinista sobre el servidor.
- `dev.ini` — config PHP de desarrollo (habilita `pdo_mysql`).

Entidades sincronizadas (almacenamiento genérico `entities`): `user`, `profile`, `client`, `service`, `retention_config`, `quote`, `quote_version`, `job`, `job_quote`, `job_activity`, `job_material`, `report`, `report_job`, `report_version`, `collection_account`, `collection_method`, `payment`, `payment_assignment`, `consolidated_collection`, `payment_adjustment`, `payment_refund`, `material`, `purchase`, `inventory_movement` y `inventory_stock` (proyección derivada del servidor, de solo lectura para el cliente). Contrato en `shared/contracts/openapi.yaml`.

## Desarrollo local

Requisito: PHP 8.x CLI con `pdo_mysql` y MariaDB/MySQL local en `127.0.0.1:3306` (base `cotixgo_dev`; credenciales de desarrollo en variables `COTIXGO_DB_*` o valores por defecto de `src/bootstrap.php`).

```powershell
php -c backend/dev.ini backend/tools/migrate.php
php -c backend/dev.ini -S 0.0.0.0:8080 -t backend/public
php -c backend/dev.ini backend/tests/e2e.php
```

Respuesta de `GET /health`: `{"status":"ok","service":"cotixgo-api"}`. Solo datos sintéticos.

### Recuperación de contraseña por correo

`POST /auth/recover` emite un código de 6 dígitos de un solo uso (CSPRNG; en
`recovery_codes` solo queda su SHA-256) y `POST /auth/reset` lo consume para
fijar la contraseña nueva — invalidando todos los tokens de la cuenta. La
respuesta de `/auth/recover` es siempre 200 uniforme (exista o no el correo).
Límites antiabuso: caducidad 15 min, máx. 5 intentos por código (luego el
código queda bloqueado), enfriamiento 60 s entre emisiones, máx. 3 códigos/h
por cuenta y 20/h por IP — todo en silencio y configurable por entorno
(`COTIXGO_RECOVERY_TTL_SECONDS`, `_MAX_ATTEMPTS`, `_COOLDOWN_SECONDS`,
`_MAX_PER_HOUR`, `_IP_MAX_PER_HOUR`).

El envío lo hace `src/mail.php` según `COTIXGO_MAIL_DRIVER`:

- `outbox` (por defecto): escribe en `mail_outbox` — correo simulado, sin
  salida real. Es el modo de desarrollo y pruebas.
- `smtp`: PHPMailer con credenciales del `cotixgo-config.php` del hosting
  (`COTIXGO_SMTP_HOST/PORT/SECURE/USER/PASS`, remitente
  `COTIXGO_MAIL_FROM/_FROMNAME`, autoload por `COTIXGO_PHPMAILER_AUTOLOAD`).
- `mail`: `mail()` vía el MTA local del hosting.

## Despliegue (Hostinger)

El docroot del virtual host debe apuntar a `backend/public/`. El archivo `.htaccess` dirige todas las rutas al front controller.

Disposición en el sitio (hosting compartido, subdominio dedicado `cotixgo.jcadenas.com` con docroot `public_html/`):

```
<raiz-del-sitio>/
  public_html/          ← contenido de backend/public (index.php, .htaccess)
  src/                  ← backend/src
  migrations/           ← backend/migrations
  tools/                ← backend/tools
  storage/              ← backend/storage (photos/, logos/ — fuera del docroot,
                         protegido además por su propio .htaccess)
  cotixgo-config.php    ← credenciales reales, fuera del docroot y de Git
```

`index.php` resuelve `../src/` relativo a su propio directorio, así que basta con
que `src/` quede como hermano del docroot. Los binarios y la configuración quedan
fuera del acceso público por construcción.

**Credenciales:** el hosting compartido no permite definir variables de entorno
por sitio. `bootstrap.php` carga `../cotixgo-config.php` (relativo a `src/`) si
existe; el archivo hace `putenv()` de `COTIXGO_DB_DSN`, `COTIXGO_DB_USER` y
`COTIXGO_DB_PASS` (plantilla: `backend/cotixgo-config.example.php`, excluido por
`.gitignore`).

**Migraciones:** `php tools/migrate.php` con las variables `COTIXGO_DB_*` del
entorno o cargando el config privado (el CLI sí recibe `putenv` del archivo).

**Correo de recuperación:** implementado (código de un solo uso + `/auth/reset`).
El envío real requiere un buzón SMTP configurado en `cotixgo-config.php` del
servidor (`COTIXGO_MAIL_DRIVER=smtp` + `COTIXGO_SMTP_*`) — mientras no exista,
el driver `outbox` simula el correo sin salida real.

Una vez desplegado, la app Android toma la URL de producción en build:
`./gradlew assembleRelease -PCOTIXGO_API_BASE_URL=https://<host>/` (o env
`COTIXGO_API_BASE_URL`). Sin esa propiedad la build release queda sin
endpoint y la app lo informa como "servidor no configurado", conservando
los datos locales. La URL es pública — no es un secreto — pero nunca debe
versionarse una URL de desarrollo como endpoint release.
