# Spec: recupero de acceso y corte de sesiones del portal de socios

Fecha: 2026-12-03
Estado: implementado

## 1. Qué resuelve

Completa el ciclo de vida de credenciales para los socios (`CLIENTE`) en el portal web, en espejo de lo que ya existe para el staff:

1. **Cambio de contraseña propio del socio:** un socio autenticado en el portal debe poder cambiar su propia contraseña conociendo la actual, cerrando en el acto todas sus sesiones activas.
2. **Reset administrativo de acceso:** si un socio olvida su contraseña o quedó mal cargado su email, el staff (`ADMIN` o `GERENCIA`) debe poder anularle la contraseña actual, cortar sus sesiones vigentes y emitirle un nuevo código de activación de un solo uso para que vuelva a completar `/api/v1/clientes/registro` (conservando su email en el padrón salvo que lo corrija en el registro).

## 2. Alcance

Incluye:
- Migración `V13__cliente_sesiones_validas_desde.sql` agregando `sesiones_validas_desde` a `clientes`.
- Validación de vigencia de sesión del `CLIENTE` en `JwtAuthenticationFilter` (chequeo de `iat`, `contrasena IS NOT NULL` y `sesionesValidasDesde < emitidoEn`).
- Revocación masiva de refresh tokens del socio en `ClienteRefreshTokenRepository` y `ClienteRefreshTokenService`.
- Endpoints `PUT /api/v1/clientes/cambiar-contrasena` y `POST /api/v1/clientes/{id}/resetear-acceso` con sus reglas en `SecurityConfig`, lógica en `ClienteService`/`ClienteServiceImpl` y tests unitarios, de integración y adversariales.

**No incluye:**
- Envío automático de emails de recuperación (el código de activación se entrega en persona o por canal directo desde el mostrador, usando `ClienteAltaResponse`).
- Cambios en `AUTHZ-MATRIX.md`, `DESPLIEGUE.md` o aceptaciones legales L3 / migración `V14`.

## 3. Modelo de autorización

- **Quién puede llamar a esto:**
  - `PUT /api/v1/clientes/cambiar-contrasena`: exclusivamente `CLIENTE`.
  - `POST /api/v1/clientes/{id}/resetear-acceso`: exclusivamente `ADMIN` y `GERENCIA`.
- **Ownership y solapamiento de IDs entre `usuarios` y `clientes`:**
  - `PUT /api/v1/clientes/cambiar-contrasena` toma la identidad del `AuthPrincipal` (`principal.id()`), nunca de un campo del body ni de un path variable. Como las tablas `usuarios` y `clientes` tienen secuencias independientes que arrancan en `1`, sus `id` se solapan.
  - Por eso en `SecurityConfig` la regla `PUT /api/v1/clientes/cambiar-contrasena` -> `hasRole("CLIENTE")` **debe ir ANTES** del comodín `PUT /api/v1/clientes/**` -> `hasAnyRole("ADMIN", "GERENCIA")`. Si un `ADMIN` o `GERENCIA` pudiera entrar al endpoint, su `principal.id()` (de `usuarios`) terminaría modificando al socio que casualmente comparte ese mismo número de `id` en `clientes`.
  - `POST /api/v1/clientes/{id}/resetear-acceso` requiere regla explícita `hasAnyRole("ADMIN", "GERENCIA")` en `SecurityConfig`. La regla existente `POST /api/v1/clientes` es de path exacto, por lo que sin una regla propia este subpath caería en `.anyRequest().authenticated()` y permitiría que cualquier `CLIENTE` reseteara el acceso de otro socio.
- **Pregunta de sanity check:**
  - *¿Qué pasa si un `CLIENTE` recién registrado llama a `POST /api/v1/clientes/{id}/resetear-acceso` con un `id` que no es el suyo (o el suyo)?* **403 Forbidden** en `SecurityConfig`.
  - *¿Qué pasa si un `ADMIN` o `GERENCIA` llama a `PUT /api/v1/clientes/cambiar-contrasena`?* **403 Forbidden** en `SecurityConfig` (protege contra la colisión de IDs entre `usuarios` y `clientes`).
  - *¿Qué pasa si un `CLIENTE` llama a `PUT /api/v1/usuarios/cambiar-contrasena`?* **403 Forbidden** por la regla `hasAnyRole("ADMIN", "GERENCIA")` de usuarios.
- **Endpoints nuevos:**

| Método | Ruta | Quién puede | Notas |
|---|---|---|---|
| PUT | `/api/v1/clientes/cambiar-contrasena` | `CLIENTE` — **solo la propia** | Identidad desde `AuthPrincipal`; exige contraseña actual; corta access y refresh tokens previos. Va antes de `PUT /api/v1/clientes/**` en `SecurityConfig`. |
| POST | `/api/v1/clientes/{id}/resetear-acceso` | `ADMIN`, `GERENCIA` | Anula `contrasena`, genera nuevo `codigoActivacion` de un solo uso, corta access y refresh tokens previos y conserva `email`. Devuelve `ClienteAltaResponse`. |

## 4. Datos

- **Migración `V13__cliente_sesiones_validas_desde.sql`:**
  `ALTER TABLE clientes ADD COLUMN sesiones_validas_desde TIMESTAMPTZ;`
- **`Cliente.sesionesValidasDesde`:** campo `Instant` anotado con `@JsonIgnore` y `@Column(name = "sesiones_validas_desde")`. Queda en `null` por defecto al dar de alta o construir la entidad; nunca se expone en respuestas JSON ni se acepta desde un request body.
- **DTOs reutilizados:**
  - Request de cambio propio: `CambioContrasenaRequest` (solo `contrasenaActual` y `nuevaContrasena`, sin `id` ni `email`/`nombre` para evitar mass assignment).
  - Response de cambio propio: `ClienteResponse` (sin `contrasena` ni `codigoActivacion`).
  - Response de `resetear-acceso`: `ClienteAltaResponse` (expone el nuevo `codigoActivacion` una única vez para que el staff lo entregue al socio; nunca expone `contrasena`).
- **Preservación de `email` en `resetearAcceso`:** se mantiene el `email` en la fila para no perder el dato de contacto en el padrón; al volver a pasar por `POST /api/v1/clientes/registro` con el código nuevo, el socio puede reutilizar su mismo email o corregirlo si estaba mal tipeado.

## 5. Validación

- `CambioContrasenaRequest` ya valida `@NotBlank` en `contrasenaActual` y `nuevaContrasena`, y `@Size(min = 8, max = 72)` en `nuevaContrasena`.
- `ClienteServiceImpl.cambiarContrasenaPropia` valida además el límite de 72 bytes UTF-8 (`validarBytesContrasena`) antes de invocar BCrypt.
- Si el socio no tiene contraseña cargada o `contrasenaActual` no coincide -> `IllegalArgumentException` (`400 Bad Request`).
- Si `nuevaContrasena` coincide con la contraseña actual -> `IllegalArgumentException` (`400 Bad Request`).

## 6. Casos de error / borde

| Caso | Status | Comportamiento |
|---|---|---|
| Token de `CLIENTE` sin `iat`, de `id` inexistente, con `contrasena == null` o emitido en/antes de `sesionesValidasDesde` | 401 | Rechazado por `JwtAuthenticationFilter` (`tieneSesionVigente`) |
| Cookie `clienteRefreshToken` previa a un cambio de contraseña o reset | 401 | Revocada en bloque por `ClienteRefreshTokenService.revocarTodosDe` |
| `ADMIN` o `GERENCIA` llama a `PUT /api/v1/clientes/cambiar-contrasena` | 403 | Bloqueado por `SecurityConfig` (`hasRole("CLIENTE")`) |
| `CLIENTE` llama a `POST /api/v1/clientes/{id}/resetear-acceso` | 403 | Bloqueado por `SecurityConfig` (`hasAnyRole("ADMIN", "GERENCIA")`) |
| `resetear-acceso` sobre un `id` inexistente | 404 | `RecursoNoEncontradoException` |
| Contraseña actual incorrecta o nueva igual a la actual | 400 | `IllegalArgumentException` |
| Contraseña nueva > 72 bytes UTF-8 | 400 | `IllegalArgumentException` |

Nota temporal: como `iat` en JWT tiene precisión de segundos y la comparación exige `sesionesValidasDesde < emitidoEn`, los tokens emitidos dentro del mismo segundo del corte también se invalidan; un nuevo login inmediatamente posterior debe esperar el cambio de segundo (en tests, `Thread.sleep(1100)`).

## 7. Tests a agregar

- **Unit (`ClienteServiceTest`):**
  - Mock de `ClienteRefreshTokenService`.
  - `cambiarContrasenaPropia`: éxito (hashea, mueve `sesionesValidasDesde`, llama `revocarTodosDe`), contraseña actual incorrecta, nueva igual a la actual, > 72 bytes UTF-8.
  - `resetearAcceso`: anula `contrasena`, genera nuevo `codigoActivacion`, conserva `email`, mueve `sesionesValidasDesde` y llama `revocarTodosDe`.
- **Integración (`ClienteControllerIntegrationTest`):**
  - Flujo completo de `PUT /api/v1/clientes/cambiar-contrasena` por `CLIENTE` (y login con nueva clave tras `Thread.sleep(1100)`).
  - Flujo completo de `POST /api/v1/clientes/{id}/resetear-acceso` por `ADMIN` y `GERENCIA`: devuelve nuevo `codigoActivacion` sin exponer `contrasena`, permite volver a pasar por `/registro` (inclusive corrigiendo el email) e iniciar sesión tras `Thread.sleep(1100)`.
- **Adversarial (`AtaquesIntegrationTest`):**
  - `ADMIN` / `GERENCIA` en `PUT /api/v1/clientes/cambiar-contrasena` -> `403`, y `CLIENTE` en `PUT /api/v1/usuarios/cambiar-contrasena` -> `403`.
  - `CLIENTE` en `POST /api/v1/clientes/{id}/resetear-acceso` (propio y ajeno) -> `403`.
  - Cambio de contraseña propio del socio y `resetear-acceso` por staff matan en el acto tanto el access token previo (`401` en `GET /api/v1/clientes/{id}`) como la cookie `clienteRefreshToken` previa (`401` en `POST /api/v1/clientes/refresh`).
  - Token de `CLIENTE` sin `iat` o con `id` inexistente -> `401`.

## 8. Checklist antes de mergear

- [x] `AUTHZ-MATRIX.md` actualizado con las filas nuevas/modificadas.
- [x] Tests corridos y en verde.
- [x] `/security-review` corrido sobre el diff.
