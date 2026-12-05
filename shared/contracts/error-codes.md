# CotixGo — Convención de errores de API (v0.3)

Convención compartida entre backend PHP y clientes (Android/web). v0.2 añade los códigos usados por el contrato de sincronización de F3; v0.3 documenta `IMMUTABLE_FINANCIAL` (F6/F7).

## Envelope de error

Toda respuesta de error usa HTTP apropiado y cuerpo JSON:

```json
{
  "error": {
    "code": "VALIDATION_ERROR",
    "message": "El campo 'client_id' es obligatorio.",
    "details": { "field": "client_id" }
  }
}
```

- `code`: identificador estable en `SCREAMING_SNAKE_CASE`; no cambia entre versiones menores.
- `message`: texto legible para el usuario/desarrollador.
- `details`: objeto opcional con contexto (campo, entidad, conflicto).

## Códigos iniciales

| HTTP | `code` | Uso |
|---|---|---|
| 400 | `VALIDATION_ERROR` | Entrada inválida o incompleta. |
| 400 | `IDEMPOTENCY_KEY_REUSED` | Misma `operation_id` con payload distinto. |
| 401 | `UNAUTHENTICATED` | Sesión/token ausente o inválido. |
| 403 | `FORBIDDEN` | Autenticado pero sin permiso sobre el recurso. |
| 404 | `NOT_FOUND` | Recurso o endpoint inexistente. |
| 409 | `SYNC_CONFLICT` | Operación sincronizada rechazada por conflicto de estado/versión. |
| 409 | `INVALID_STATE_TRANSITION` | Transición no permitida según el estado actual de la entidad. |
| 422 | `BUSINESS_RULE_VIOLATION` | Regla de negocio incumplida (p. ej. intentar aplicar a una Cuenta o Consolidado un importe mayor que su saldo pendiente). |
| 500 | `INTERNAL_ERROR` | Error no controlado del servidor. |
| 401 | `INVALID_CREDENTIALS` | Email/contraseña incorrectos en login. |
| 409 | `ACCOUNT_EXISTS` | Registro con un email ya asociado a una cuenta. |
| 400 | `RESET_INVALID` | `/auth/reset`: código incorrecto, inexistente, ya consumido o consumo ganado por una solicitud concurrente. |
| 400 | `RESET_EXPIRED` | `/auth/reset`: el código correcto ya caducó (15 min). |
| 400 | `RESET_TOO_MANY_ATTEMPTS` | `/auth/reset`: 5 intentos fallidos — el código queda bloqueado. |
| 503 | `RECOVERY_UNAVAILABLE` | `/auth/recover` y `/auth/reset`: recuperación no disponible temporalmente — sin driver de correo real configurado (producción exige `smtp`/`mail`; los simulados no cuentan) o sin secreto `COTIXGO_RECOVERY_PEPPER`. Respuesta uniforme para cualquier correo válido: no revela cuentas ni emite código. |

## Resultados por operación (`/sync/push`)

Dentro de `results[]`, cada operación devuelve `status` (`APPLIED` | `REJECTED` | `CONFLICT`) y, cuando aplica, un `code` de motivo. Estos códigos no son errores HTTP: el lote siempre responde 200 y cada operación decide por separado.

| `code` | Uso |
|---|---|
| `INVALID_TRANSITION` | Transición de estado no permitida desde el estado persistido actual. |
| `DEPENDENCY` | La entidad referenciada por la operación aún no existe en el servidor (falta una operación previa). |
| `FORBIDDEN_ENTITY` | El `entity_id` —o una entidad referenciada en el payload— pertenece a otra cuenta de usuario. |
| `STALE_BASE_VERSION` | `base_server_version` no coincide con la versión vigente del servidor. |
| `VERSION_CONFLICT` | Versión de Cotización concurrente conservada; el documento queda marcado para resolución. |
| `CONFLICT_BLOCKED` | Transición hacia `EMITIDA`/`APROBADA` bloqueada mientras el documento tiene un conflicto de versiones sin resolver. |
| `IMMUTABLE_FINANCIAL` | Reintento con `entity_id` ya persistido pero campos estables distintos: los eventos financieros (Pago, asignación, ajuste, Reembolso) y los movimientos de inventario (`inventory_movement`, F8) son append-only y no admiten edición. |
| `VALIDATION_ERROR` | Payload incompleto o inválido para la entidad. También cubre las reglas F7 (elegibilidad de Cuenta para Consolidado, doble vínculo, remanente de Reembolso, piso de corrección) y las F8 (mínimos de Material/Compra, líneas válidas, confirmación con ≥1 línea, consistencia tipo↔origen del movimiento, consumo vinculado append-only y saldo proyectado `inventory_stock` de solo lectura para el cliente). |

## Reglas

- Los clientes deben tratar `code` como contrato estable y `message` como texto variable.
- Los errores HTTP de sincronización usan `details.entity_id`/`details.operation_id` cuando apliquen; los resultados por operación de `/sync/push` llevan `operation_id` y `entity_id` como campos propios del resultado.
- Un error nunca deja al cliente con estado ambiguo: la operación fue aceptada, rechazada o marcada como conflicto.

### Pagos y saldos (D13-B)

- El importe **aplicado** a una Cuenta de Cobro o Consolidado no puede superar su saldo pendiente.
- El importe **total recibido** de un pago sí puede superar el saldo de un documento: al asignarse se aplica únicamente lo necesario para cubrirlo y el excedente permanece `UNASSIGNED` dentro del mismo pago, disponible para futuras asignaciones.
- El excedente `UNASSIGNED` no es un error de negocio: es un estado legítimo del pago y no debe devolverse como `BUSINESS_RULE_VIOLATION`.
