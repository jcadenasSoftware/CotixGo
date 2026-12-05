<?php

declare(strict_types=1);

/**
 * Prueba de carrera del consumo de códigos de recuperación (revisión PR
 * #41): dos solicitudes concurrentes de /auth/reset con el MISMO código
 * válido — solo una puede completar el cambio de contraseña.
 *
 * Mecánica (mismo patrón que race.php): esta conexión abre una transacción
 * y retiene el lock FOR UPDATE de la fila del código — simula a la
 * "ganadora" a medio consumir — mientras un proceso trabajador ejecuta el
 * /auth/reset real. El trabajador se bloquea en su propio FOR UPDATE (se
 * detecta por information_schema.PROCESSLIST — condición, no
 * temporización); la ganadora marca el código y confirma, y la perdedora
 * debe fallar con RESET_INVALID sin cambiar la contraseña.
 *
 * Uso: php backend/tests/recovery_race.php [base_url]
 * Requiere el servidor local activo con COTIXGO_ENV=test, driver outbox y
 * COTIXGO_RECOVERY_PEPPER configurado (los códigos solo existen con clave).
 * Datos exclusivamente sintéticos.
 */

$base = $argv[1] ?? 'http://localhost:8080';
$pass = 0;
$fail = 0;

function http(string $base, string $method, string $path, ?array $body = null, ?string $token = null): array
{
    $headers = "Content-Type: application/json\r\n";
    if ($token !== null) {
        $headers .= "Authorization: Bearer $token\r\n";
    }
    $ctx = stream_context_create(['http' => [
        'method' => $method,
        'header' => $headers,
        'content' => $body === null ? '' : json_encode($body),
        'ignore_errors' => true,
        'timeout' => 120,
    ]]);
    $raw = @file_get_contents($base . $path, false, $ctx);
    $code = 0;
    foreach ($http_response_header ?? [] as $h) {
        if (preg_match('#HTTP/\S+\s+(\d+)#', $h, $m)) {
            $code = (int) $m[1];
        }
    }
    return [$code, $raw === false ? [] : (json_decode($raw, true) ?: [])];
}

function check(string $name, bool $cond, string $extra = ''): void
{
    global $pass, $fail;
    if ($cond) {
        $pass++;
        echo "PASS $name\n";
    } else {
        $fail++;
        echo "FAIL $name $extra\n";
    }
}

require_once __DIR__ . '/../src/bootstrap.php';
$pdo = db();

// --- semilla: cuenta sintética + código vigente emitido por /auth/recover
$run = substr(bin2hex(random_bytes(4)), 0, 6);
$email = "reset-race+$run@example.test";
// Contraseñas sintéticas generadas por corrida — ninguna clave literal.
$pw = fn(string $tag): string => "pw-$run-$tag";
[$c, $reg] = http($base, 'POST', '/auth/register',
    ['email' => $email, 'password' => $pw('vieja'), 'name' => 'Race Bot']);
check('race_register', $c === 200 && isset($reg['user_id']));
$userId = $reg['user_id'] ?? '';

[$c] = http($base, 'POST', '/auth/recover', ['email' => $email]);
check('race_recover_200', $c === 200);
// El correo sale por la cola, no por la solicitud: drenar con el worker
// (outbox simulado) para que el "correo" llegue a mail_outbox.
shell_exec(PHP_BINARY . ' -c ' . escapeshellarg(__DIR__ . '/../dev.ini')
    . ' ' . escapeshellarg(__DIR__ . '/../tools/mail_worker.php'));
$rc = $pdo->query('SELECT id FROM recovery_codes WHERE user_id = ' . $pdo->quote($userId)
    . ' ORDER BY id DESC LIMIT 1')->fetch();
check('race_codigo_emitido', $rc !== false, 'sin fila en recovery_codes');
$codeId = (int) ($rc['id'] ?? 0);

// El código real viaja solo por el "correo" — el harness lo extrae del
// outbox simulado como lo haría el usuario desde su bandeja.
$body = $pdo->query('SELECT body FROM mail_outbox WHERE email = ' . $pdo->quote($email)
    . ' ORDER BY id DESC LIMIT 1')->fetchColumn();
$code = ($body !== false && preg_match('/es: (\d{6})/', (string) $body, $m)) ? $m[1] : null;
check('race_codigo_en_outbox', $code !== null);

/**
 * Espera (condición) a que el trabajador quede bloqueado en el FOR UPDATE
 * de recovery_codes que retenemos — mismo criterio que race.php: hilo
 * ajeno del mismo usuario de base con la sentencia en vuelo en dos
 * muestreos separados ~200 ms.
 */
function waitForWorkerBlocked(PDO $pdo, int $limitIters = 150): array
{
    $seen = [];
    for ($i = 0; $i < $limitIters; $i++) {
        $ids = array_map('intval', $pdo->query(
            "SELECT ID FROM information_schema.PROCESSLIST
             WHERE ID <> CONNECTION_ID()
               AND USER = SUBSTRING_INDEX(USER(), '@', 1)
               AND INFO LIKE '%recovery_codes%FOR UPDATE%'"
        )->fetchAll(PDO::FETCH_COLUMN));
        $persistent = array_values(array_intersect($ids, $seen));
        if ($persistent !== []) {
            return $persistent;
        }
        $seen = $ids;
        usleep(200_000);
    }
    return [];
}

// --- carrera: perdedor = trabajador HTTP; ganadora = esta transacción ---
$pdo->beginTransaction();
// Retenemos el lock exactamente como lo haría el consumidor ganador.
$pdo->prepare('SELECT * FROM recovery_codes WHERE user_id = ? ORDER BY id DESC LIMIT 1 FOR UPDATE')
    ->execute([$userId]);

$tmp = tempnam(sys_get_temp_dir(), 'reset_race_');
file_put_contents($tmp, json_encode(
    ['email' => $email, 'code' => $code, 'password' => $pw('worker')]));
$proc = proc_open(
    [PHP_BINARY, __DIR__ . '/reset_worker.php', $base, $tmp],
    [0 => ['pipe', 'r'], 1 => ['pipe', 'w'], 2 => ['pipe', 'w']],
    $pipes
);
fclose($pipes[0]);

$blocked = waitForWorkerBlocked($pdo);
check('race_worker_blocked_en_for_update', $blocked !== [],
    'el reset no apareció esperando el lock de recovery_codes');

// La ganadora consume dentro de su transacción: la actualización
// condicional debe afectar exactamente una fila antes de tocar nada más.
$win = $pdo->prepare('UPDATE recovery_codes SET used_at = ? WHERE id = ? AND used_at IS NULL');
$win->execute([nowUtc(), $codeId]);
check('race_ganadora_1_fila', $win->rowCount() === 1);
$pdo->prepare('UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ?')
    ->execute([password_hash($pw('winner'), PASSWORD_DEFAULT), nowUtc(), $userId]);
$pdo->prepare('DELETE FROM auth_tokens WHERE user_id = ?')->execute([$userId]);
$pdo->commit();

$out = stream_get_contents($pipes[1]);
$err = stream_get_contents($pipes[2]);
fclose($pipes[1]);
fclose($pipes[2]);
proc_close($proc);
@unlink($tmp);

// La perdedora despertó del lock, relee used_at y debe fallar sin tocar
// la contraseña: ni su UPDATE condicional ni el cambio pueden ejecutarse.
[$wCode, $wBody] = array_pad(explode("\n", (string) $out, 2), 2, '');
$wJson = json_decode($wBody, true) ?: [];
check('race_perdedora_RESET_INVALID', (int) $wCode === 400
    && ($wJson['error']['code'] ?? '') === 'RESET_INVALID',
    "http=$wCode body=$wBody err=" . (string) $err);

[$c] = http($base, 'POST', '/auth/login', ['email' => $email, 'password' => $pw('worker')]);
check('race_password_perdedora_401', $c === 401);
[$c] = http($base, 'POST', '/auth/login', ['email' => $email, 'password' => $pw('winner')]);
check('race_password_ganadora_200', $c === 200);

echo "\n$pass passed, $fail failed\n";
exit($fail > 0 ? 1 : 0);
