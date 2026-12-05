<?php

declare(strict_types=1);

/**
 * Envío de correo CotixGo. El driver efectivo se resuelve en mailDriver():
 *
 *   auto (por defecto): smtp si hay credenciales configuradas; en
 *       desarrollo/pruebas cae a 'outbox'; en producción sin credenciales
 *       NO hay driver (el servicio de recuperación responde no disponible).
 *   smtp:  PHPMailer con credenciales del archivo privado del hosting
 *          (fuera del docroot y de Git): COTIXGO_SMTP_HOST / _PORT /
 *          _SECURE (ssl|tls) / _USER / _PASS y remitente COTIXGO_MAIL_FROM
 *          / _FROMNAME. El autoload se configura con
 *          COTIXGO_PHPMAILER_AUTOLOAD (por defecto ~/vendor/autoload.php).
 *   mail:  PHP mail() a través del MTA local del hosting (sendmail/exim);
 *          solo si se elige explícitamente.
 *   outbox: registra en mail_outbox — servicio de correo SIMULADO para
 *          desarrollo y pruebas (guarda el cuerpo, incluido el código en
 *          claro). PROHIBIDO en producción: aunque se pida explícito, se
 *          ignora y el servicio queda no disponible.
 *   test-fail: simulado que siempre falla — solo pruebas (verifica el
 *          camino de envío rechazado). También prohibido en producción.
 *   test-crash: simulado que ACEPTA el correo (lo registra en mail_outbox)
 *          y termina el proceso antes de marcar la fila 'sent' — reproduce
 *          la ventana de duplicación. Solo pruebas; prohibido en producción.
 *
 * El entorno lógico es COTIXGO_ENV: solo 'dev' o 'test' habilitan los
 * drivers simulados; cualquier otro valor (o su ausencia) es producción.
 *
 * El envío es ASÍNCRONO: los endpoints encolan en mail_queue (payload
 * cifrado AES-256-GCM con clave derivada del pepper) y el transporte corre
 * fuera del tiempo visible del cliente — tools/mail_worker.php (cron de
 * hPanel) o el drenaje post-respuesta de /auth/recover cuando el SAPI
 * permite cerrarla y seguir. Así el tiempo de respuesta no revela si el
 * correo existe.
 *
 * SEMÁNTICA DE ENTREGA: AL MENOS UNA VEZ (at-least-once). SMTP no ofrece
 * clave de idempotencia — no existe entrega exactamente-una-vez. Si el
 * proceso muere tras la aceptación del transporte y antes de marcar la
 * fila 'sent', la siguiente pasada reenvía el MISMO mensaje (mismo código:
 * el payload cifrado no cambia — un reenvío nunca emite un código nuevo).
 * El correo lleva un Message-ID determinista por fila de cola como pista
 * de deduplicación best-effort (algunos proveedores la honran; SMTP no lo
 * garantiza). Peor caso real: el usuario recibe dos copias del mismo
 * código — molestia, no un riesgo de seguridad.
 *
 * Ningún driver registra credenciales ni el cuerpo del correo en logs; los
 * fallos de envío se anotan solo por mensaje, sin datos sensibles.
 */

require_once __DIR__ . '/bootstrap.php';

/** Entorno lógico: 'dev'|'test' solo si se declara; lo demás es producción. */
function cotixgoEnv(): string
{
    $e = strtolower(trim((string) (getenv('COTIXGO_ENV') ?: 'production')));
    return in_array($e, ['dev', 'test'], true) ? $e : 'production';
}

/**
 * Driver de correo efectivo, o null si no hay entrega real configurada.
 * Fuera de producción el simulado 'outbox' es el fallback; en producción
 * solo cuentan 'smtp' o 'mail' explícitos (o smtp autodetectado por
 * credenciales presentes). Los drivers simulados jamás resuelven en
 * producción — así un código de recuperación nunca queda escrito en claro
 * en mail_outbox de producción ni se finge una entrega que no existe.
 */
function mailDriver(): ?string
{
    $env = cotixgoEnv();
    $driver = strtolower(trim((string) (getenv('COTIXGO_MAIL_DRIVER') ?: 'auto')));

    if ($driver === 'auto') {
        if ((string) getenv('COTIXGO_SMTP_HOST') !== ''
            && (string) getenv('COTIXGO_SMTP_USER') !== '') {
            $driver = 'smtp';
        } else {
            $driver = $env === 'production' ? '' : 'outbox';
        }
    }
    if (in_array($driver, ['outbox', 'test-fail', 'test-crash'], true)) {
        return $env === 'production' ? null : $driver;
    }
    return in_array($driver, ['mail', 'smtp'], true) ? $driver : null;
}

/**
 * Envía el correo; true si el driver aceptó la entrega, false si falló.
 * $messageId es el Message-ID determinista de la fila de cola — pista de
 * deduplicación best-effort (ver semántica at-least-once arriba).
 */
function mailSend(string $to, string $subject, string $body, ?string $messageId = null): bool
{
    $driver = mailDriver();
    if ($driver === null) {
        return false;
    }
    try {
        switch ($driver) {
            case 'mail':
                $from = getenv('COTIXGO_MAIL_FROM') ?: 'noreply@localhost';
                $headers = 'From: ' . $from . "\r\n"
                    . 'Content-Type: text/plain; charset=UTF-8'
                    . ($messageId !== null ? "\r\n" . 'Message-ID: ' . $messageId : '');
                return mail($to, $subject, $body, $headers);

            case 'smtp':
                return mailSendSmtp($to, $subject, $body, $messageId);

            case 'test-fail': // simulado que siempre falla (solo dev/test)
                return false;

            case 'test-crash': // simulado: transporte acepta y el proceso
                // muere antes de marcar 'sent' (ventana de duplicación).
                db()->prepare('INSERT INTO mail_outbox (email, subject, body, created_at) VALUES (?, ?, ?, ?)')
                    ->execute([$to, $subject, $body, nowUtc()]);
                exit(1);

            default: // 'outbox' — correo simulado (solo dev/test)
                db()->prepare('INSERT INTO mail_outbox (email, subject, body, created_at) VALUES (?, ?, ?, ?)')
                    ->execute([$to, $subject, $body, nowUtc()]);
                return true;
        }
    } catch (Throwable $e) {
        // Solo el mensaje del fallo — nunca credenciales ni contenido.
        error_log('cotixgo mail ' . $driver . ' fallo: ' . $e->getMessage());
        return false;
    }
}

function mailSendSmtp(string $to, string $subject, string $body, ?string $messageId = null): bool
{
    $autoload = getenv('COTIXGO_PHPMAILER_AUTOLOAD')
        ?: (getenv('HOME') ?: '/home/u775031495') . '/vendor/autoload.php';
    if (!is_file($autoload)) {
        throw new RuntimeException('PHPMailer autoload no encontrado');
    }
    require_once $autoload;

    $mail = new PHPMailer\PHPMailer\PHPMailer(true);
    $mail->isSMTP();
    $mail->Host = getenv('COTIXGO_SMTP_HOST') ?: 'localhost';
    $mail->Port = (int) (getenv('COTIXGO_SMTP_PORT') ?: '465');
    $mail->SMTPAuth = true;
    $mail->Username = getenv('COTIXGO_SMTP_USER') ?: '';
    $mail->Password = getenv('COTIXGO_SMTP_PASS') ?: '';
    $secure = getenv('COTIXGO_SMTP_SECURE') ?: 'ssl';
    $mail->SMTPSecure = $secure === 'tls' ? PHPMailer\PHPMailer\PHPMailer::ENCRYPTION_STARTTLS
        : PHPMailer\PHPMailer\PHPMailer::ENCRYPTION_SMTPS;
    $mail->CharSet = 'UTF-8';
    $from = getenv('COTIXGO_MAIL_FROM') ?: ($mail->Username ?: 'noreply@localhost');
    $mail->setFrom($from, getenv('COTIXGO_MAIL_FROMNAME') ?: 'CotixGo');
    // Message-ID determinista por fila de cola: un reintento del mismo correo
    // repite el mismo identificador — pista de deduplicación para
    // proveedores que la honran (SMTP no la exige).
    if ($messageId !== null) {
        $mail->MessageID = $messageId;
    }
    $mail->addAddress($to);
    $mail->Subject = $subject;
    $mail->Body = $body;
    $mail->send();
    return true;
}

/** Correo de recuperación con el código de un solo uso. */
function sendRecoveryMail(string $email, string $code, int $ttlMinutes, ?string $messageId = null): bool
{
    return mailSend(
        $email,
        'CotixGo — Tu código de recuperación',
        "Tu código de recuperación CotixGo es: $code\n\n"
            . "Válido por $ttlMinutes minutos, de un solo uso.\n"
            . "Si no solicitaste este código, ignora este mensaje.",
        $messageId
    );
}

/** Message-ID determinista de la fila de cola (estable entre reintentos). */
function mailQueueMessageId(int $queueId): string
{
    $from = (string) (getenv('COTIXGO_MAIL_FROM') ?: '');
    $domain = str_contains($from, '@') ? substr($from, strrpos($from, '@') + 1) : 'cotixgo.local';
    return sprintf('<mailq-%d@%s>', $queueId, $domain);
}

// ============================ Cola de correo ============================
// /auth/recover ENCOLA y responde sin esperar al transporte: el envío SMTP
// sincrónico dentro de la solicitud delataría la existencia de la cuenta
// por el tiempo de respuesta. El drenaje corre fuera del tiempo visible:
//   - tools/mail_worker.php por cron de hPanel (hosting compartido: no hay
//     crontab ni workers permanentes por SSH), o
//   - tras enviar la respuesta, si el SAPI permite cerrarla y seguir
//     (litespeed_finish_request / fastcgi_finish_request).
// El payload viaja CIFRADO (AES-256-GCM, clave derivada del pepper): la
// cola nunca guarda el código en claro.

/** Clave de cifrado de la cola: derivada del pepper (dominio separado —
 *  no se reutiliza la clave HMAC como clave de cifrado). */
function mailQueueKey(): ?string
{
    $pepper = getenv('COTIXGO_RECOVERY_PEPPER');
    return (is_string($pepper) && strlen($pepper) >= 16)
        ? hash_hmac('sha256', 'cotixgo-mail-queue-v1', $pepper, true)
        : null;
}

/** Cifra un payload de cola; null si no hay clave (servicio no disponible). */
function mailQueueEncrypt(string $plain): ?string
{
    $key = mailQueueKey();
    if ($key === null) {
        return null;
    }
    $iv = random_bytes(12);
    $tag = '';
    $ct = openssl_encrypt($plain, 'aes-256-gcm', $key, OPENSSL_RAW_DATA, $iv, $tag);
    if ($ct === false) {
        return null;
    }
    return base64_encode($iv) . '.' . base64_encode($tag) . '.' . base64_encode($ct);
}

/** Descifra un payload de cola; null si falta clave o el tag no verifica. */
function mailQueueDecrypt(string $blob): ?string
{
    $key = mailQueueKey();
    if ($key === null) {
        return null;
    }
    $parts = explode('.', $blob, 3);
    if (count($parts) !== 3) {
        return null;
    }
    [$ivB64, $tagB64, $ctB64] = $parts;
    $iv = base64_decode($ivB64, true);
    $tag = base64_decode($tagB64, true);
    $ct = base64_decode($ctB64, true);
    if ($iv === false || $tag === false || $ct === false) {
        return null;
    }
    $plain = openssl_decrypt($ct, 'aes-256-gcm', $key, OPENSSL_RAW_DATA, $iv, $tag);
    return $plain === false ? null : $plain;
}

/** Encola un correo de recuperación; el código va cifrado en payload. */
function mailQueueEnqueueRecovery(PDO $pdo, string $email, string $code, int $recoveryCodeId): bool
{
    $payload = mailQueueEncrypt($code);
    if ($payload === null) {
        return false;
    }
    $pdo->prepare(
        'INSERT INTO mail_queue (kind, email, payload, recovery_code_id, next_retry_at, created_at)
         VALUES (?, ?, ?, ?, ?, ?)'
    )->execute(['recovery', $email, $payload, $recoveryCodeId, nowUtc(), nowUtc()]);
    return true;
}

function mailQueueCfg(string $key, int $default): int
{
    $v = (int) (getenv('COTIXGO_MAILQ_' . $key) ?: 0);
    return $v > 0 ? $v : $default;
}

/**
 * Drena la cola: procesa hasta N entregas pendientes y vencidas.
 * Devuelve conteos ['sent','dead','retried','skipped'].
 *
 * - GET_LOCK serializa workers: el cron de hPanel y el drenaje
 *   post-respuesta compiten por el mismo lock — solo uno trabaja a la
 *   vez, así que ninguna fila activa se procesa simultáneamente.
 * - Reclamo atómico pending→sending: dos pasadas nunca procesan la misma
 *   fila a la vez (un reintento legítimo sí puede reenviar el mismo
 *   mensaje tras una interrupción — ver at-least-once abajo).
 * - Recuperación de 'sending' huérfanos: solo se ejecuta ya con el lock
 *   tomado — cualquier fila 'sending' visible aquí pertenece a un worker
 *   muerto (uno vivo seguiría reteniendo el lock y esta pasada no correría).
 * - ENTREGA AL MENOS UNA VEZ: SMTP no ofrece clave de idempotencia. Si el
 *   proceso muere entre la aceptación del transporte y el marcado 'sent',
 *   la fila queda 'sending', la siguiente pasada la reencola y el MISMO
 *   correo (mismo código, mismo Message-ID) sale otra vez — duplicado
 *   acotado a esa ventana, nunca un código nuevo.
 * - Un correo de recuperación cuyo código ya se consumió o caducó pasa a
 *   'dead' sin enviarse (entregarlo sería inútil y confuso).
 * - Tras COTIXGO_MAILQ_MAX_ATTEMPTS fallos (def. 4, con espera
 *   COTIXGO_MAILQ_RETRY_SECONDS entre intentos, def. 300 s) el correo
 *   muere Y el código se invalida: no queda un código activo que nadie
 *   recibió.
 */
function mailDrainQueue(): array
{
    $stats = ['sent' => 0, 'dead' => 0, 'retried' => 0, 'skipped' => 0];
    $pdo = db();
    if ((int) $pdo->query("SELECT GET_LOCK('cotixgo_mail_worker', 0)")->fetchColumn() !== 1) {
        $stats['skipped'] = -1; // otro worker activo
        return $stats;
    }
    try {
        if (mailDriver() === null) {
            return $stats;
        }
        // Reencolar envíos 'sending' huérfanos: bajo GET_LOCK, toda fila
        // 'sending' visible es de un worker muerto — si ese worker siguió
        // adelante tras aceptar el transporte pero antes de marcar 'sent',
        // este reencolado produce UN reenvío del mismo mensaje (mismo
        // código y Message-ID), que es el precio del at-least-once.
        $pdo->exec("UPDATE mail_queue SET status = 'pending' WHERE status = 'sending'");

        $maxAttempts = mailQueueCfg('MAX_ATTEMPTS', 4);
        $retrySecs = mailQueueCfg('RETRY_SECONDS', 300);
        $batch = mailQueueCfg('BATCH', 25);

        $q = $pdo->prepare("SELECT * FROM mail_queue
            WHERE status = 'pending' AND next_retry_at <= ? ORDER BY id LIMIT ?");
        $q->bindValue(1, nowUtc());
        $q->bindValue(2, $batch, PDO::PARAM_INT);
        $q->execute();
        $rows = $q->fetchAll();

        foreach ($rows as $row) {
            $claim = $pdo->prepare("UPDATE mail_queue SET status = 'sending'
                WHERE id = ? AND status = 'pending'");
            $claim->execute([$row['id']]);
            if ($claim->rowCount() !== 1) {
                $stats['skipped']++;
                continue;
            }
            $id = (int) $row['id'];
            $dead = function (?string $err = null, bool $counted = false) use ($pdo, $id, &$stats) {
                $pdo->prepare("UPDATE mail_queue SET status = 'dead', last_error = COALESCE(?, last_error),
                    attempts = attempts + ? WHERE id = ?")->execute([$err, $counted ? 1 : 0, $id]);
                $stats['dead']++;
            };
            $retry = function (string $err) use ($pdo, $id, $retrySecs, &$stats) {
                $pdo->prepare("UPDATE mail_queue SET status = 'pending',
                    attempts = attempts + 1, last_error = ?, next_retry_at = ?
                    WHERE id = ?")
                    ->execute([substr($err, 0, 190),
                        gmdate('Y-m-d H:i:s', time() + $retrySecs), $id]);
                $stats['retried']++;
            };

            $rcId = $row['recovery_code_id'];
            $rcRow = null;
            if ($row['kind'] === 'recovery' && $rcId !== null) {
                $rc = $pdo->prepare('SELECT used_at, expires_at FROM recovery_codes WHERE id = ?');
                $rc->execute([$rcId]);
                $rcRow = $rc->fetch() ?: null;
                // Código consumido o caducado: entregarlo ya no tiene efecto.
                if ($rcRow === null || $rcRow['used_at'] !== null
                    || strtotime($rcRow['expires_at'] . ' UTC') <= time()) {
                    $dead('code consumed or expired');
                    continue;
                }
            }
            $plain = mailQueueDecrypt((string) $row['payload']);
            if ($plain === null) {
                $dead('payload undecryptable');
                continue;
            }

            $ttlMin = $rcRow !== null
                ? max(1, (int) ceil((strtotime($rcRow['expires_at'] . ' UTC') - time()) / 60))
                : 15;
            $messageId = mailQueueMessageId($id);
            $sent = match ($row['kind']) {
                'recovery' => sendRecoveryMail((string) $row['email'], $plain, $ttlMin, $messageId),
                default => false,
            };
            if ($sent) {
                $pdo->prepare("UPDATE mail_queue SET status = 'sent', sent_at = ? WHERE id = ?")
                    ->execute([nowUtc(), $id]);
                $stats['sent']++;
                continue;
            }
            $attempts = (int) $row['attempts'] + 1;
            if ($attempts >= $maxAttempts) {
                $dead('send failed, retries exhausted', true);
                // El código jamás llegó: se invalida para que no quede
                // activo un código que nadie recibió.
                if ($row['kind'] === 'recovery' && $rcId !== null) {
                    $pdo->prepare('UPDATE recovery_codes SET used_at = ?
                        WHERE id = ? AND used_at IS NULL')->execute([nowUtc(), $rcId]);
                }
            } else {
                $retry('send failed');
            }
        }
    } finally {
        $pdo->query("SELECT RELEASE_LOCK('cotixgo_mail_worker')");
    }
    return $stats;
}
