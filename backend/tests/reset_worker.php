<?php

declare(strict_types=1);

/**
 * Trabajador de la prueba de consumo concurrente de códigos de recuperación
 * (recovery_race.php): ejecuta UN POST /auth/reset contra la API local con
 * el cuerpo JSON dado en un archivo temporal y vuelca "HTTP_CODE\nBODY" a
 * stdout. Datos exclusivamente sintéticos.
 *
 * Uso: php reset_worker.php <base_url> <json_body_file>
 */

[$script, $base, $bodyFile] = $argv;

$body = file_get_contents($bodyFile);
if ($body === false) {
    fwrite(STDERR, "no se pudo leer $bodyFile\n");
    exit(2);
}

$ctx = stream_context_create(['http' => [
    'method' => 'POST',
    'header' => "Content-Type: application/json\r\n",
    'content' => $body,
    'ignore_errors' => true,
    // El reset puede quedar bloqueado en el lock de fila del código: sin
    // límite corto de cliente; el orquestador controla la liberación.
    'timeout' => 120,
]]);
$raw = @file_get_contents($base . '/auth/reset', false, $ctx);
$code = 0;
foreach ($http_response_header ?? [] as $h) {
    if (preg_match('#HTTP/\S+\s+(\d+)#', $h, $m)) {
        $code = (int) $m[1];
    }
}
if ($raw === false) {
    fwrite(STDERR, "reset falló\n");
    exit(3);
}
echo $code . "\n" . $raw;
