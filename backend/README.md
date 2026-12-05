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

`POST /auth/recover` emite un código de 6 dígitos de un solo uso (CSPRNG) y
`POST /auth/reset` lo consume para fijar la contraseña nueva — invalidando
todos los tokens de la cuenta. La respuesta de `/auth/recover` es siempre
200 uniforme (exista o no el correo), incluido un fallo posterior del
transporte (la cola reintenta y, al agotar, invalida el código: nadie lo
recibió). Si el servicio no puede entregar correo, `/auth/recover` y
`/auth/reset` responden **503 `RECOVERY_UNAVAILABLE`** — idéntico para
cualquier correo válido, antes de consultar la cuenta.

**Entrega asíncrona (sin canal temporal):** el correo no sale dentro de la
solicitud HTTP — un SMTP sincrónico delataría la existencia de la cuenta por
la demora. `/auth/recover` solo encola en `mail_queue` (payload cifrado
AES-256-GCM, clave derivada del pepper — nunca el código en claro) y el
transporte corre fuera del tiempo visible:

- **Post-respuesta:** si el SAPI permite cerrar la respuesta y seguir
  (`litespeed_finish_request` / `fastcgi_finish_request` — LiteSpeed en
  Hostinger), `/auth/recover` drena la cola tras responder. El cliente ya
  recibió su 200; el SMTP corre después.
- **Worker cron:** `tools/mail_worker.php` procesa la cola (GET_LOCK evita
  solapes con el drenaje post-respuesta). En Hostinger el cron se define en
  hPanel → Cron Jobs (no hay `crontab` por SSH):
  `php /home/USUARIO/domains/jcadenas.com/cotixgo-app/tools/mail_worker.php`
  cada minuto. Es la red de seguridad si el post-respuesta no está
  disponible o una entrega queda pendiente de reintento.

Reintentos: cada fallo reprograma `next_retry_at` (+`COTIXGO_MAILQ_RETRY_SECONDS`,
def. 300 s) hasta `COTIXGO_MAILQ_MAX_ATTEMPTS` (def. 4); entonces la entrega
muere (`dead`) **y el código se invalida** — nunca queda un código activo
que nadie recibió. Un correo cuyo código ya se consumió o caducó pasa a
`dead` sin enviarse. Una fila de cola por código (`UNIQUE recovery_code_id`)
+ reclamo atómico `pending→sending` impiden filas/envíos paralelos.

**Semántica de entrega: AL MENOS UNA VEZ.** SMTP no ofrece clave de
idempotencia — no existe exactamente-una-vez. Si el worker muere entre la
aceptación del transporte y el marcado `sent`, la fila queda `sending` y la
siguiente pasada (bajo `GET_LOCK`, que garantiza que el reclamante murió)
la reencola y reenvía **el mismo correo** — mismo código (el payload
cifrado no cambia; un reintento jamás emite un código nuevo) y mismo
`Message-ID` determinista `mailq-<id>` como pista de deduplicación
best-effort para proveedores que la honran. Ventana de duplicación real:
aceptación SMTP → marca `sent` (milisegundos). Peor caso: el usuario recibe
dos copias del mismo código — molestia, no un riesgo.

Seguridad del código:

- **Hash con clave:** en `recovery_codes` solo queda el HMAC-SHA-256 del
  código bajo `COTIXGO_RECOVERY_PEPPER` (config privado, mín. 16 caracteres).
  Un SHA-256 plano permitiría probar las 10^6 combinaciones fuera de línea
  con una copia de la tabla. Sin pepper válido el servicio no emite códigos.
- **Consumo atómico:** `/auth/reset` bloquea la fila del código con
  `SELECT ... FOR UPDATE` y lo marca con una actualización condicional
  (`used_at IS NULL`) que debe afectar exactamente una fila — dos
  solicitudes concurrentes con el mismo código se serializan y solo una
  restablece la contraseña (`tests/recovery_race.php` lo demuestra).
- **Límites silenciosos:** caducidad 15 min, máx. 5 intentos por código
  (luego queda bloqueado), enfriamiento 60 s entre emisiones, máx. 3
  códigos/h por cuenta y 20/h por IP — configurables por entorno
  (`COTIXGO_RECOVERY_TTL_SECONDS`, `_MAX_ATTEMPTS`, `_COOLDOWN_SECONDS`,
  `_MAX_PER_HOUR`, `_IP_MAX_PER_HOUR`).

El envío lo hace `src/mail.php` según `COTIXGO_MAIL_DRIVER` y `COTIXGO_ENV`:

- `auto` (por defecto): `smtp` si hay credenciales `COTIXGO_SMTP_*`;
  en `COTIXGO_ENV=dev|test` cae a `outbox`; en producción sin credenciales
  no hay driver y el servicio responde `RECOVERY_UNAVAILABLE`.
- `outbox`: escribe en `mail_outbox` — correo simulado que guarda el cuerpo
  (código en claro). **Solo dev/test**: en producción se rechaza aunque se
  pida explícito. `test-fail`: simulado que siempre falla (solo pruebas).
- `smtp`: PHPMailer con credenciales del `cotixgo-config.php` del hosting
  (`COTIXGO_SMTP_HOST/PORT/SECURE/USER/PASS`, remitente
  `COTIXGO_MAIL_FROM/_FROMNAME`, autoload por `COTIXGO_PHPMAILER_AUTOLOAD`).
- `mail`: `mail()` vía el MTA local del hosting (selección explícita).

Para correr `tests/e2e.php` y `tests/recovery_race.php` en local el servidor
debe arrancar con `COTIXGO_ENV=test` y un `COTIXGO_RECOVERY_PEPPER` de
prueba (16+ caracteres), y las pruebas necesitan `COTIXGO_ENV=test` +
`COTIXGO_MAIL_DRIVER=outbox` en el entorno del proceso para drenar la cola;
los servidores auxiliares se pasan a e2e.php por `E2E_BASE_TTL`,
`E2E_BASE_FAIL`, `E2E_BASE_NOPEPPER`, `E2E_BASE_PROD_OUTBOX` y
`E2E_BASE_PROD_AUTO`.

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

**Correo de recuperación:** implementado (código de un solo uso + `/auth/reset`
+ cola `mail_queue` cifrada). En producción el servicio solo opera si hay
entrega real configurada: `COTIXGO_ENV=production` + `COTIXGO_MAIL_DRIVER=smtp`
+ `COTIXGO_SMTP_*` en el `cotixgo-config.php` del servidor, además de
`COTIXGO_RECOVERY_PEPPER` (generar con `php -r "echo bin2hex(random_bytes(32));"`).
Mientras no exista el buzón, `/auth/recover` responde `RECOVERY_UNAVAILABLE`
uniforme y la app muestra el aviso de no disponible — el driver simulado
`outbox` jamás corre en producción. La entrega es asíncrona: `/auth/recover`
drena la cola tras responder si el SAPI lo permite; además conviene un cron
de hPanel cada minuto con
`php /home/USUARIO/domains/jcadenas.com/cotixgo-app/tools/mail_worker.php`
como red de seguridad para reintentos.

Una vez desplegado, la app Android toma la URL de producción en build:
`./gradlew assembleRelease -PCOTIXGO_API_BASE_URL=https://<host>/` (o env
`COTIXGO_API_BASE_URL`). Sin esa propiedad la build release queda sin
endpoint y la app lo informa como "servidor no configurado", conservando
los datos locales. La URL es pública — no es un secreto — pero nunca debe
versionarse una URL de desarrollo como endpoint release.
