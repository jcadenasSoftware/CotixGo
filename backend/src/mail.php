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
 *
 * El entorno lógico es COTIXGO_ENV: solo 'dev' o 'test' habilitan los
 * drivers simulados; cualquier otro valor (o su ausencia) es producción.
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
    if (in_array($driver, ['outbox', 'test-fail'], true)) {
        return $env === 'production' ? null : $driver;
    }
    return in_array($driver, ['mail', 'smtp'], true) ? $driver : null;
}

/** Envía el correo; true si el driver aceptó la entrega, false si falló. */
function mailSend(string $to, string $subject, string $body): bool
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
                    . 'Content-Type: text/plain; charset=UTF-8';
                return mail($to, $subject, $body, $headers);

            case 'smtp':
                return mailSendSmtp($to, $subject, $body);

            case 'test-fail': // simulado que siempre falla (solo dev/test)
                return false;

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

function mailSendSmtp(string $to, string $subject, string $body): bool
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
    $mail->addAddress($to);
    $mail->Subject = $subject;
    $mail->Body = $body;
    $mail->send();
    return true;
}

/** Correo de recuperación con el código de un solo uso. */
function sendRecoveryMail(string $email, string $code, int $ttlMinutes): bool
{
    return mailSend(
        $email,
        'CotixGo — Tu código de recuperación',
        "Tu código de recuperación CotixGo es: $code\n\n"
            . "Válido por $ttlMinutes minutos, de un solo uso.\n"
            . "Si no solicitaste este código, ignora este mensaje."
    );
}
