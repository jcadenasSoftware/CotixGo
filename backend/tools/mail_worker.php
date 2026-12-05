<?php

declare(strict_types=1);

/**
 * Worker de la cola de correo (mail_queue): drena las entregas pendientes.
 *
 * Uso:
 *   php tools/mail_worker.php
 *
 * Pensado para el cron de hPanel (hosting compartido: no hay crontab ni
 * workers permanentes vía SSH) y para ejecución manual por SSH. En cada
 * pasada procesa hasta COTIXGO_MAILQ_BATCH correos (def. 25) cuyo
 * next_retry_at ya venció; GET_LOCK evita solapamiento entre instancias.
 *
 * Configuración sugerida en hPanel → Cron Jobs (cada minuto):
 *   php /home/USUARIO/domains/jcadenas.com/cotixgo-app/tools/mail_worker.php
 *
 * Nunca registra códigos ni contenido: solo conteos.
 */

require_once __DIR__ . '/../src/bootstrap.php';
require_once __DIR__ . '/../src/mail.php';

$stats = mailDrainQueue();
echo json_encode($stats) . "\n";
exit(0);
