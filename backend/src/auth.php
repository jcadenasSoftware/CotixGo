<?php

declare(strict_types=1);

/**
 * Autenticación F3: registro e inicio de sesión con email + contraseña y
 * recuperación de contraseña por correo (código temporal de un solo uso;
 * solo su HMAC se persiste — el correo se encola cifrado en mail_queue y
 * lo entrega el drenaje de src/mail.php fuera del tiempo visible, para que
 * la demora del SMTP no revele si la cuenta existe). Solo datos sintéticos.
 */

require_once __DIR__ . '/bootstrap.php';
require_once __DIR__ . '/mail.php';

function issueToken(PDO $pdo, string $userId): array
{
    $token = bin2hex(random_bytes(32));
    $expires = gmdate('Y-m-d H:i:s', time() + 30 * 86400);
    $pdo->prepare('INSERT INTO auth_tokens (token, user_id, expires_at, created_at) VALUES (?, ?, ?, ?)')
        ->execute([$token, $userId, $expires, nowUtc()]);
    return ['user_id' => $userId, 'token' => $token, 'expires_at' => str_replace(' ', 'T', $expires) . 'Z'];
}

function handleRegister(): void
{
    $in = jsonBody();
    $email = trim((string) ($in['email'] ?? ''));
    $password = (string) ($in['password'] ?? '');
    $localUserId = (string) ($in['local_user_id'] ?? '');

    if (!filter_var($email, FILTER_VALIDATE_EMAIL) || strlen($password) < 6) {
        fail(400, 'VALIDATION_ERROR', 'Email válido y contraseña de al menos 6 caracteres son obligatorios.');
    }
    $pdo = db();

    $stmt = $pdo->prepare('SELECT id FROM users WHERE email = ?');
    $stmt->execute([$email]);
    if ($stmt->fetch() !== false) {
        fail(409, 'ACCOUNT_EXISTS', 'Ya existe una cuenta con ese correo. Usa inicio de sesión.');
    }

    // La identidad canónica es la cuenta del servidor: se adopta el UUID local
    // si está libre; si ya pertenece a otra cuenta se emite uno nuevo.
    $userId = $localUserId !== '' && preg_match('/^[0-9a-fA-F-]{36}$/', $localUserId) ? $localUserId : '';
    if ($userId !== '') {
        $stmt = $pdo->prepare('SELECT id FROM users WHERE id = ?');
        $stmt->execute([$userId]);
        if ($stmt->fetch() !== false) {
            $userId = '';
        }
    }
    if ($userId === '') {
        $userId = uuid();
    }

    $pdo->prepare('INSERT INTO users (id, email, password_hash, created_at, updated_at) VALUES (?, ?, ?, ?, ?)')
        ->execute([$userId, $email, password_hash($password, PASSWORD_DEFAULT), nowUtc(), nowUtc()]);
    audit($pdo, $userId, null, null, 'user', $userId, 'REGISTER', ['email' => $email]);

    respond(200, issueToken($pdo, $userId));
}

function handleLogin(): void
{
    $in = jsonBody();
    $email = trim((string) ($in['email'] ?? ''));
    $password = (string) ($in['password'] ?? '');

    $pdo = db();
    $stmt = $pdo->prepare('SELECT id, password_hash FROM users WHERE email = ?');
    $stmt->execute([$email]);
    $row = $stmt->fetch();
    if ($row === false || !password_verify($password, $row['password_hash'])) {
        fail(401, 'INVALID_CREDENTIALS', 'Correo o contraseña incorrectos.');
    }
    audit($pdo, $row['id'], null, null, 'user', $row['id'], 'LOGIN', null);
    respond(200, issueToken($pdo, $row['id']));
}

// Recuperación por correo — límites antiabuso (valores elegidos y su razón):
//   - código de 6 dígitos (random_int, CSPRNG), TTL 15 min: ventana corta
//     que un usuario real puede completar en el teléfono.
//   - máx. 5 intentos por código: 10^6 combinaciones / 5 intentos ≈ 0.0005%
//     de acierto por fuerza bruta antes del bloqueo del código.
//   - enfriamiento 60 s entre emisiones a la misma cuenta y máx. 3 códigos
//     por hora por cuenta: frena spam al buzón del titular.
//   - máx. 20 códigos por hora por IP: frena abuso distribuido por cuenta.
// Todo es configurable por entorno (COTIXGO_RECOVERY_*) para las pruebas;
// los límites se aplican en silencio (la respuesta siempre es la misma) para
// no revelar si una dirección está registrada.
function recoveryCfg(string $key, int $default): int
{
    $v = (int) (getenv('COTIXGO_RECOVERY_' . $key) ?: 0);
    return $v > 0 ? $v : $default;
}

/**
 * Secreto del hash de códigos (COTIXGO_RECOVERY_PEPPER): vive solo en el
 * config privado del servidor/entorno — nunca en Git, logs ni respuestas.
 * Un código de 6 dígitos tiene solo 10^6 combinaciones: con SHA-256 plano
 * bastaría una copia de recovery_codes para probarlas todas fuera de
 * línea; el HMAC con clave del servidor cierra esa vía. Mínimo 16
 * caracteres; si falta o es inválido, el servicio queda NO disponible —
 * jamás se emite ni persiste un código con hash sin clave.
 */
function recoveryPepper(): ?string
{
    $p = getenv('COTIXGO_RECOVERY_PEPPER');
    return (is_string($p) && strlen($p) >= 16) ? $p : null;
}

/** HMAC-SHA-256 del código bajo la clave del servidor (null si no hay). */
function recoveryCodeHash(string $code): ?string
{
    $pepper = recoveryPepper();
    return $pepper === null ? null : hash_hmac('sha256', $code, $pepper);
}

/**
 * Puerta de disponibilidad del servicio de recuperación: exige un driver
 * de correo con entrega real configurada (los simulados no cuentan en
 * producción) y el secreto de hash. Se evalúa ANTES de consultar la cuenta
 * para que la respuesta 503 sea idéntica para cualquier correo válido.
 */
function recoveryUnavailable(): void
{
    fail(503, 'RECOVERY_UNAVAILABLE',
        'La recuperación por correo no está disponible temporalmente. Inténtalo más tarde.');
}

function handleRecover(): void
{
    $in = jsonBody();
    $email = trim((string) ($in['email'] ?? ''));
    if (!filter_var($email, FILTER_VALIDATE_EMAIL)) {
        fail(400, 'VALIDATION_ERROR', 'Email no válido.');
    }

    // Sin entrega real de correo o sin secreto de hash: misma respuesta
    // para cualquier correo válido, sin emitir código ni escribir nada y
    // sin consultar si la cuenta existe (no hay enumeración posible).
    if (mailDriver() === null || recoveryPepper() === null) {
        recoveryUnavailable();
    }

    $pdo = db();
    $stmt = $pdo->prepare('SELECT id FROM users WHERE email = ?');
    $stmt->execute([$email]);
    $row = $stmt->fetch();
    if ($row !== false) {
        $userId = $row['id'];
        $ip = (string) ($_SERVER['REMOTE_ADDR'] ?? '');
        $cooldown = recoveryCfg('COOLDOWN_SECONDS', 60);
        $maxHour = recoveryCfg('MAX_PER_HOUR', 3);
        $maxIpHour = recoveryCfg('IP_MAX_PER_HOUR', 20);

        $q = $pdo->prepare('SELECT COUNT(*) AS n, MAX(created_at) AS last_at
            FROM recovery_codes WHERE user_id = ? AND created_at > ?');
        $q->execute([$userId, gmdate('Y-m-d H:i:s', time() - 3600)]);
        $agg = $q->fetch();

        $qIp = $pdo->prepare('SELECT COUNT(*) FROM recovery_codes
            WHERE request_ip = ? AND created_at > ?');
        $qIp->execute([$ip, gmdate('Y-m-d H:i:s', time() - 3600)]);
        $ipCount = (int) $qIp->fetchColumn();

        $cooling = $agg['last_at'] !== null
            && strtotime($agg['last_at'] . ' UTC') > time() - $cooldown;
        $allowed = !$cooling
            && (int) $agg['n'] < $maxHour
            && $ipCount < $maxIpHour;

        if ($allowed) {
            $ttl = recoveryCfg('TTL_SECONDS', 900);
            // Código CSPRNG de un solo uso; se guarda solo su HMAC-SHA-256
            // bajo la clave privada del servidor (verificada arriba).
            $code = str_pad((string) random_int(0, 999999), 6, '0', STR_PAD_LEFT);
            // Código + correo encolado en UNA transacción: o quedan los dos
            // o ninguno — nunca un código activo sin su entrega encolada.
            // El correo viaja cifrado en mail_queue; el transporte NO se
            // invoca dentro de esta solicitud (la demora del SMTP delataría
            // que la cuenta existe).
            $pdo->beginTransaction();
            $pdo->prepare(
                'INSERT INTO recovery_codes (user_id, code_hash, request_ip, expires_at, created_at)
                 VALUES (?, ?, ?, ?, ?)'
            )->execute([
                $userId, recoveryCodeHash($code), $ip,
                gmdate('Y-m-d H:i:s', time() + $ttl), nowUtc(),
            ]);
            if (mailQueueEnqueueRecovery($pdo, $email, $code, (int) $pdo->lastInsertId())) {
                $pdo->commit();
            } else {
                // Sin entrega encolada no puede quedar un código activo.
                $pdo->rollBack();
            }
        }
    }
    // Respuesta uniforme: mismo código y cuerpo para correo registrado,
    // desconocido, limitado por frecuencia o fallo posterior del transporte
    // (el drenaje ocurre fuera del tiempo visible del cliente).
    $body = json_encode(['status' => 'ok'], JSON_UNESCAPED_UNICODE | JSON_THROW_ON_ERROR);
    if (!headers_sent()) {
        http_response_code(200);
        header('Content-Type: application/json');
        header('Content-Length: ' . strlen($body));
    }
    echo $body;
    // Drenaje post-respuesta: si el SAPI permite cerrar la respuesta al
    // cliente y seguir (LiteSpeed/FPM), se intenta la entrega aquí mismo
    // DESPUÉS de responder — el cliente nunca espera al SMTP. Sin esa
    // capacidad (p. ej. php -S en desarrollo) drena el worker de cron.
    $drain = null;
    if (function_exists('fastcgi_finish_request')) {
        $drain = 'fastcgi_finish_request';
    } elseif (function_exists('litespeed_finish_request')) {
        $drain = 'litespeed_finish_request';
    }
    if ($drain !== null) {
        try {
            $drain();
            mailDrainQueue();
        } catch (Throwable $e) {
            error_log('cotixgo mail drain: ' . $e->getMessage());
        }
    }
    exit;
}

function handleResetPassword(): void
{
    $in = jsonBody();
    $email = trim((string) ($in['email'] ?? ''));
    $code = trim((string) ($in['code'] ?? ''));
    $password = (string) ($in['password'] ?? '');

    if (!filter_var($email, FILTER_VALIDATE_EMAIL) || $code === '' || strlen($password) < 6) {
        fail(400, 'VALIDATION_ERROR', 'Email válido, código y contraseña de al menos 6 caracteres son obligatorios.');
    }

    // Sin secreto de hash ningún código puede validarse: misma respuesta de
    // servicio no disponible, antes de consultar la cuenta.
    if (recoveryPepper() === null) {
        recoveryUnavailable();
    }

    $pdo = db();
    $stmt = $pdo->prepare('SELECT id FROM users WHERE email = ?');
    $stmt->execute([$email]);
    $user = $stmt->fetch();
    $generic = fn() => fail(400, 'RESET_INVALID', 'El código es inválido o ya no está vigente.');
    if ($user === false) {
        $generic();
    }
    $codeHash = recoveryCodeHash($code);

    // Lectura y consumo del código dentro de UNA transacción con bloqueo de
    // fila (FOR UPDATE, InnoDB/MariaDB): dos solicitudes concurrentes con el
    // mismo código se serializan aquí y solo una puede llegar al consumo.
    $pdo->beginTransaction();
    $q = $pdo->prepare('SELECT * FROM recovery_codes WHERE user_id = ? ORDER BY id DESC LIMIT 1 FOR UPDATE');
    $q->execute([$user['id']]);
    $rc = $q->fetch();
    if ($rc === false || $rc['used_at'] !== null) {
        $pdo->rollBack();
        $generic();
    }

    $maxAttempts = recoveryCfg('MAX_ATTEMPTS', 5);
    if ((int) $rc['attempts'] >= $maxAttempts) {
        $pdo->rollBack();
        fail(400, 'RESET_TOO_MANY_ATTEMPTS', 'Demasiados intentos; solicita un código nuevo.');
    }
    if (!hash_equals($rc['code_hash'], $codeHash)) {
        // El contador de intentos incorrectos se confirma aunque el
        // restablecimiento falle (forma parte del bloqueo anti fuerza bruta).
        $pdo->prepare('UPDATE recovery_codes SET attempts = attempts + 1 WHERE id = ?')
            ->execute([$rc['id']]);
        $pdo->commit();
        $generic();
    }
    if (strtotime($rc['expires_at'] . ' UTC') <= time()) {
        $pdo->rollBack();
        fail(400, 'RESET_EXPIRED', 'El código expiró; solicita uno nuevo.');
    }

    // Consumo atómico: la actualización condicional debe tocar exactamente
    // una fila — si un competidor ganó la carrera tras nuestro SELECT, 0
    // filas afectadas hacen fallar este intento antes de tocar nada más.
    $upd = $pdo->prepare('UPDATE recovery_codes SET used_at = ? WHERE id = ? AND used_at IS NULL');
    $upd->execute([nowUtc(), $rc['id']]);
    if ($upd->rowCount() !== 1) {
        $pdo->rollBack();
        $generic();
    }
    // Éxito: un solo uso, nueva contraseña con el mismo algoritmo existente
    // y cierre de todas las sesiones (el restablecimiento invalida tokens).
    $pdo->prepare('UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ?')
        ->execute([password_hash($password, PASSWORD_DEFAULT), nowUtc(), $user['id']]);
    $pdo->prepare('DELETE FROM auth_tokens WHERE user_id = ?')->execute([$user['id']]);
    $pdo->commit();
    audit($pdo, $user['id'], null, null, 'user', $user['id'], 'PASSWORD_RESET', null);

    respond(200, ['status' => 'ok']);
}
