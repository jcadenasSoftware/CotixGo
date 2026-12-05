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

Respuesta de `GET /health`: `{"status":"ok","service":"cotixgo-api"}`. La recuperación de acceso usa `mail_outbox` local — **no envía correo real y el flujo está incompleto**: el token registrado en el outbox no es consumido por ningún endpoint de restablecimiento (proveedor y endpoint pendientes). Solo datos sintéticos.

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

**Correo de recuperación:** pendiente — `mail_outbox` es solo un outbox local; el
endpoint de restablecimiento y el proveedor SMTP siguen sin implementar
(docs/03 registro 1.24 y nota de §4).

Una vez desplegado, la app Android toma la URL de producción en build:
`./gradlew assembleRelease -PCOTIXGO_API_BASE_URL=https://<host>/` (o env
`COTIXGO_API_BASE_URL`). Sin esa propiedad la build release queda sin
endpoint y la app lo informa como "servidor no configurado", conservando
los datos locales. La URL es pública — no es un secreto — pero nunca debe
versionarse una URL de desarrollo como endpoint release.
