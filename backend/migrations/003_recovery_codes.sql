-- Recuperación de contraseña por correo: códigos temporales de un solo uso.
-- Solo se guarda el HMAC-SHA-256 del código bajo COTIXGO_RECOVERY_PEPPER
-- (clave privada del servidor) — nunca el código en claro ni un hash sin
-- clave, para que una copia de esta tabla no permita probar las 10^6
-- combinaciones fuera de línea.
-- attempts cuenta intentos fallidos de /auth/reset sobre el código vigente;
-- used_at marca el consumo (un solo uso) y expires_at la caducidad.
-- request_ip habilita el límite por IP de emisión de códigos.
CREATE TABLE IF NOT EXISTS recovery_codes (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id CHAR(36) NOT NULL,
    code_hash CHAR(64) NOT NULL,
    request_ip VARCHAR(45) NOT NULL DEFAULT '',
    attempts INT NOT NULL DEFAULT 0,
    expires_at DATETIME NOT NULL,
    used_at DATETIME NULL,
    created_at DATETIME NOT NULL,
    INDEX idx_user (user_id),
    INDEX idx_expires (expires_at)
);
