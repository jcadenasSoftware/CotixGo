<?php

declare(strict_types=1);

/**
 * Envío de correo CotixGo. El driver se elige por COTIXGO_MAIL_DRIVER:
 *
 *   outbox (por defecto): registra en mail_outbox — servicio de correo
 *       simulado para desarrollo y pruebas. No sale correo real.
 *   mail:  PHP mail() a través del MTA local del hosting (sendmail/exim).
 *   smtp:  PHPMailer con credenciales del archivo privado del hosting
 *          (fuera del docroot y de Git): COTIXGO_SMTP_HOST / _PORT /
 *          _SECURE (ssl|tls) / _USER / _PASS y remitente COTIXGO_MAIL_FROM
 *          / _FROMNAME. El autoload se configura con
 *          COTIXGO_PHPMAILER_AUTOLOAD (por defecto ~/vendor/autoload.php).
 *
 * Ningún driver registra credenciales ni el cuerpo del correo en logs; los
 * fallos de envío se anotan solo por mensaje, sin datos sensibles.
 */

require_once __DIR__ . '/bootstrap.php';

/** Envía el correo; true si el driver aceptó la entrega, false si falló. */
function mailSend(string $to, string $subject, string $body): bool
{
    $driver = getenv('COTIXGO_MAIL_DRIVER') ?: 'outbox';
    try {
        switch ($driver) {
            case 'mail':
                $from = getenv('COTIXGO_MAIL_FROM') ?: 'noreply@localhost';
                $headers = 'From: ' . $from . "\r\n"
                    . 'Content-Type: text/plain; charset=UTF-8';
                return mail($to, $subject, $body, $headers);

            case 'smtp':
                return mailSendSmtp($to, $subject, $body);

            default: // 'outbox' — correo simulado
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
