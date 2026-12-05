-- Cola de correo para entrega asíncrona (recuperación de contraseña):
-- /auth/recover encola y responde sin esperar al transporte SMTP, para que
-- el tiempo de respuesta no revele si el correo existe.
-- payload lleva el contenido sensible CIFRADO (AES-256-GCM, clave derivada
-- de COTIXGO_RECOVERY_PEPPER) — nunca el código en claro.
-- status: pending → sending (reclamo atómico del worker) → sent | dead.
-- next_retry_at aplaza los reintentos; attempts acota el número máximo.
-- recovery_code_id enlaza la entrega con el código emitido (UNIQUE: una
-- sola FILA de cola por código — evita encolar el mismo envío dos veces;
-- no garantiza una sola ENTREGA: un reenvío tras interrupción puede
-- entregar el mismo mensaje otra vez — ver semántica abajo).
-- Semántica: AL MENOS UNA VEZ — SMTP no tiene clave de idempotencia; si el
-- worker muere tras la aceptación y antes de 'sent', la fila 'sending'
-- huérfana se reencola y el MISMO mensaje (mismo código, mismo Message-ID)
-- se envía otra vez. Nunca un código nuevo por un reenvío.
CREATE TABLE IF NOT EXISTS mail_queue (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    kind VARCHAR(32) NOT NULL,
    email VARCHAR(190) NOT NULL,
    payload TEXT NOT NULL,
    recovery_code_id BIGINT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'pending',
    attempts INT NOT NULL DEFAULT 0,
    last_error VARCHAR(190) NOT NULL DEFAULT '',
    next_retry_at DATETIME NOT NULL,
    sent_at DATETIME NULL,
    created_at DATETIME NOT NULL,
    UNIQUE KEY uq_recovery_code (recovery_code_id),
    INDEX idx_status_retry (status, next_retry_at)
);
