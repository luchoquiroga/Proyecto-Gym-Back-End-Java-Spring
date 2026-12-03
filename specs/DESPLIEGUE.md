# Despliegue: qué configurar antes del primer arranque

Fecha: 2026-09-15

Guía para levantar este backend desde cero en Render + Supabase. Escrita para el caso
de **recrear producción completa** (base vacía, servicio nuevo), que es el
escenario donde más cosas pueden salir mal en silencio.

La base estuvo en Neon hasta el 2026-10-05. Se pasó a Supabase porque el plan
gratis de Neon cuenta horas de cómputo y el de Supabase no: la base queda prendida
siempre, con el mismo almacenamiento (500 MB).

---

## 1. Supabase (base de datos)

Creá el proyecto **en la misma región que el servicio de Render** (si no, cada
consulta paga el viaje entre regiones) y guardá la contraseña de la base. Cuatro
cosas que importan:

**La base tiene que estar COMPLETAMENTE vacía.** No es un capricho: este proyecto
tiene `spring.flyway.baseline-on-migrate=true` con `baseline-version=1`. Si el
esquema tiene aunque sea una tabla y no existe todavía `flyway_schema_history`,
Flyway asume que esa base ya está "en la versión 1" y **se saltea la migración
`V1__baseline.sql`**, que es justamente la que crea todas las tablas. Después
`ddl-auto=validate` no encuentra nada y la app no arranca. Un proyecto nuevo de
Supabase trae el esquema `public` vacío; las tablas propias de Supabase viven en
otros esquemas (`auth`, `storage`, ...) y Flyway no las mira.

**Apagá la Data API (Project Settings → API).** Supabase publica por REST todas
las tablas de `public`, y Flyway crea las nuestras ahí: sin RLS, cualquiera con la
clave `anon` (que no es secreta, está pensada para ir en un front) leería
`usuarios`, `clientes` y `pagos` sin pasar por este backend. Nosotros no usamos esa
API, así que se apaga entera.

Desde la V8 hay además una segunda red: todas las tablas tienen RLS activo **sin
políticas**. Si la Data API se prende por error, `anon` lee cero filas. La app no se
entera: Flyway migra como dueño de las tablas, que se saltea RLS, y la app atiende con
`gimnasio_runtime`, que tiene `BYPASSRLS` (V10, abajo). No le agregues
`FORCE ROW LEVEL SECURITY`, porque eso sí deja sin datos a Flyway. Desde la V10, además,
`anon` y `authenticated` no tienen ningún permiso sobre las tablas.

**Son dos usuarios de base, no uno (desde la V10).** Flyway migra con el dueño
(`postgres.<ref>`), y la app atiende cada pedido con `gimnasio_runtime`, que puede leer,
insertar y modificar, pero **no puede borrar pagos, socios ni cuentas de staff**, ni
tocar el esquema. Solo borra planes y refresh tokens, que es lo único que la app borra.
Así la regla "un pago no se borra, se anula" la impone la base y no solo el código. El
detalle está en el comentario de la V10, y `PermisosDeLaBaseIntegrationTest` lo verifica.

`gimnasio_runtime` se crea a mano, **una vez y antes de desplegar la V10**, en el
editor SQL de Supabase (que corre como `postgres`). La contraseña la generás vos y va
solo a Render, nunca al repo:

```sql
CREATE ROLE gimnasio_runtime LOGIN PASSWORD '<contraseña nueva>' BYPASSRLS NOINHERIT;
```

Por el pooler se conecta como `gimnasio_runtime.<ref>`, con el mismo `<ref>` que
`postgres.<ref>`. Si no existe cuando arranca la V10, el `GRANT` falla y la app no
levanta: es a propósito.

**Hay que usar el pooler, no la conexión directa.** La conexión directa
(`db.<ref>.supabase.co`) es solo IPv6 y Render sale por IPv4: no conecta. En
"Connect" elegí **Session pooler** (puerto 5432). No uses el Transaction pooler
(puerto 6543): no soporta los prepared statements que usan Hibernate y Flyway.

**La URL de Supabase no es una URL JDBC.** Supabase te da algo como:

```
postgresql://postgres.<ref>:[YOUR-PASSWORD]@aws-0-<región>.pooler.supabase.com:5432/postgres
```

y Spring necesita el prefijo `jdbc:`, el usuario y la contraseña por separado:

```
DB_URL=jdbc:postgresql://aws-0-<región>.pooler.supabase.com:5432/postgres?sslmode=require
DB_USER=postgres.<ref>
DB_PASSWORD=<la contraseña del proyecto>
```

Ojo con el usuario: a través del pooler es `postgres.<ref>`, no `postgres` a secas.

**No conectes este repo con la integración de GitHub de Supabase.** Esa integración
aplica las migraciones de una carpeta `supabase/migrations/` en cada push, y el
esquema de este proyecto ya lo maneja Flyway (`src/main/resources/db/`). Dos
sistemas migrando la misma base se pisan: el caso típico es la trampa del baseline
de arriba. Las credenciales tampoco van al repo: viven solo en Render.

**Límites del plan gratis.** El proyecto se pausa después de 7 días sin actividad
(el uso diario y el job de medianoche lo evitan) y no trae backups descargables:
los saca un workflow de GitHub Actions todos los días (§8).

---

## 2. Render: variables de entorno

> **El Render de producción usa `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` y
> `SPRING_DATASOURCE_PASSWORD`** (verificado el 2026-10-24), no `DB_URL`, `DB_USER` y
> `DB_PASSWORD`. Son equivalentes: Spring lee las `SPRING_DATASOURCE_*` directo y les da
> prioridad sobre `application.properties`. Donde abajo dice `DB_USER` o `DB_PASSWORD`, en
> ese servicio va la `SPRING_DATASOURCE_*` correspondiente.

| Variable | ¿Obligatoria? | Qué poner |
|---|---|---|
| `DB_URL` | **Sí** | La URL JDBC del Session pooler de Supabase, como arriba |
| `DB_USER` | **Sí** | El usuario de la app: `gimnasio_runtime.<ref>` (desde la V10; antes `postgres.<ref>`) |
| `DB_PASSWORD` | **Sí** | La contraseña de `gimnasio_runtime` |
| `DB_MIGRATION_USER` | **Sí** (desde la V10) | El dueño, con el que migra Flyway: `postgres.<ref>`. Sin esta variable Flyway usa el mismo usuario que la app |
| `DB_MIGRATION_PASSWORD` | **Sí** (desde la V10) | Contraseña de la base de Supabase (la del proyecto) |
| `JWT_SECRET` | **Sí** | Cadena aleatoria de **32 caracteres o más** (ver abajo) |
| `ADMIN_INITIAL_PASSWORD` | **Sí en el primer arranque** | Contraseña del admin inicial, mínimo 12 caracteres |
| `ADMIN_INITIAL_USERNAME` | No (default `admin`) | Nombre de usuario del admin inicial |
| `CORS_ALLOWED_ORIGINS` | Sí, cuando exista la web | Origen del frontend, ej. `https://mi-gym.vercel.app`. Default: `http://localhost:5173` |
| `PORT` | No | La define Render sola |
| `JWT_ACCESS_EXPIRATION_MS` | No | Default 30 min |
| `JWT_REFRESH_EXPIRATION_MS` | No | Default 30 días |
| `REFRESH_COOKIE_SECURE` | No | Default `true`, correcto en producción |
| `REFRESH_COOKIE_SAMESITE` | No | Default `Lax` (desde el 2026-10-23; antes `None`). Detrás del proxy de Vercel la web y el API son el mismo sitio, así que no hace falta `None`. Solo poner `None` si la web vuelve a llamar al API en otro dominio |
| `RATE_LIMIT_TRUSTED_PROXIES` | No (default `1`) | Cuántos proxies propios hay delante de la app, para que el límite de intentos de login tome la IP real del usuario de `X-Forwarded-For`. `1` = solo Render; `2` = Vercel + Render. Ver §7 |
| `SWAGGER_ENABLED` | No (default `false`) | `true` publica Swagger (`/swagger-ui/index.html`, `/v3/api-docs`). Apagado en producción a propósito: muestra el mapa completo de la API. Prenderlo solo un rato si hace falta consultar el contrato desplegado |

### Sobre `JWT_SECRET`

`JwtService` hace `Keys.hmacShaKeyFor(secreto.getBytes())`: **usa los bytes
crudos del string, no lo decodifica de base64**, aunque el parámetro se llame
`secretoBase64`. En la práctica: el valor tiene que tener **al menos 32
caracteres**, o la librería rechaza la clave por débil y la app no arranca.

Generar uno:

```bash
openssl rand -base64 48
```

Cambiar este valor invalida todos los tokens emitidos: todo el mundo tiene que
volver a loguearse. En un despliegue nuevo no importa.

### Sobre `ADMIN_INITIAL_PASSWORD`

Es la contraseña del primer administrador, el que vas a usar para entrar y crear
al resto del staff. Antes había un `admin123` escrito en el código; ahora sale de
esta variable y **no tiene valor por defecto**.

Solo se usa cuando la tabla `usuarios` está vacía. Concretamente:

- Base vacía + variable configurada → crea el admin y sigue.
- Base vacía + variable ausente → **la app no arranca**, con un mensaje que dice
  exactamente qué falta. Es deliberado: es preferible no levantar a levantar con
  una credencial adivinable.
- Base con usuarios → la variable se ignora por completo.

Como vas a recrear la base, **configurala antes del primer deploy**. Cambiarla
después no cambia la contraseña del admin ya creado: eso se hace desde el API
(`PUT /api/v1/usuarios/cambiar-contrasena`).

---

## 3. Orden de los pasos

1. Crear el proyecto en Supabase, apagar la Data API y verificar que el esquema
   `public` esté vacío.
2. Crear `gimnasio_runtime` en el editor SQL (§1).
3. Cargar **todas** las variables de la tabla en Render.
4. Recién ahí, desplegar.

Invertir 3 y 4 es el error que cuesta caro: el primer arranque contra base vacía
sin `ADMIN_INITIAL_PASSWORD` falla, y sin `DB_*` ni siquiera conecta.

### Pasar a la V10 una base que ya está andando

Con la base de producción ya creada, el cambio va en pasos que nunca dejan a la app sin
poder arrancar:

1. Crear `gimnasio_runtime` en el editor SQL de Supabase (§1).
2. En Render, agregar `DB_MIGRATION_USER` y `DB_MIGRATION_PASSWORD` con **los mismos
   valores que hoy tienen** `SPRING_DATASOURCE_USERNAME` y `SPRING_DATASOURCE_PASSWORD`
   (o `DB_USER` y `DB_PASSWORD`, según cuál use el servicio). No cambia nada todavía.
3. Desplegar la V10 (merge a `master`). Flyway, como dueño, le da los permisos a
   `gimnasio_runtime`; la app sigue entrando como dueña.
4. En Render, cambiar `SPRING_DATASOURCE_USERNAME` a `gimnasio_runtime.<ref>` y
   `SPRING_DATASOURCE_PASSWORD` a su contraseña. Render redespliega solo.
5. Verificar: login en la web, un cobro de prueba y anularlo. Y en el editor SQL,
   `SELECT usename, count(*) FROM pg_stat_activity WHERE datname = 'postgres' GROUP BY 1;`
   tiene que mostrar las conexiones de la app como `gimnasio_runtime`.

Si el paso 4 falla (no conecta), se vuelve atrás restaurando `SPRING_DATASOURCE_USERNAME` y
`SPRING_DATASOURCE_PASSWORD`:
los permisos de la V10 no le molestan al dueño.

---

## 4. Qué pasa en el primer arranque

1. **Flyway** corre las migraciones en orden: `V1` crea todas las tablas, `V2`
   agrega el código de activación de clientes, `V3` el autor de cada pago, `V4`
   la unicidad del nombre de usuario.
2. **`DataInitializer`** siembra, solo si las tablas están vacías:
   - el usuario administrador, con las variables de arriba;
   - dos planes base: "Pase Mensual" ($32.500, 30 días) y "Pase Diario / Clase"
     ($1.000, 1 día). **Revisá que esos precios sean los actuales**: quedaron
     escritos en el código hace tiempo y se pueden editar después desde el API,
     pero conviene no arrancar con precios viejos.

---

## 5. Verificación post-deploy

```bash
curl https://<tu-servicio>.onrender.com/ping

curl -X POST https://<tu-servicio>.onrender.com/api/v1/usuarios/login \
  -H "Content-Type: application/json" \
  -d '{"nombre":"admin","contrasena":"<la que configuraste>"}'
```

Swagger está apagado en producción (ver `SWAGGER_ENABLED`): el contrato se consulta en
local, en `http://localhost:8080/swagger-ui/index.html`.

---

## 6. Cosas que conviene saber

**El vencimiento automático depende de que el servicio esté despierto.**
`VencimientoScheduler` corre con `@Scheduled(cron = "0 0 0 * * *", zone = ZONA_GIMNASIO)`,
es decir a medianoche de Argentina. En el plan gratuito de Render el
servicio **se duerme por inactividad**, y un servicio dormido no ejecuta tareas
programadas: si nadie usa el sistema de noche, los socios no pasan a MOROSO ni a
INACTIVO ese día. No es un bug del código, es el plan de hosting. Si importa,
las salidas son un plan que no duerma, un ping externo que lo mantenga vivo, o
recalcular el estado al consultarlo en vez de por tarea programada.

**El pool de conexiones usa los defaults de Hikari** (10 conexiones abiertas), que
entran en el límite del Session pooler del plan gratis de Supabase. Con Neon el pool
estaba configurado para vaciarse solo, así Neon podía suspender el cómputo; se sacó
al pasar a Supabase, que no cobra por horas de cómputo. Si algún día se vuelve a una
base que factura cómputo, esa configuración está en el commit `35bcdd4`.

**La zona horaria del contenedor es UTC, pero la app no depende de eso (desde la Fase 9).**
El `Dockerfile` no la fija y no hace falta: el cron declara su zona
(`America/Argentina/Buenos_Aires`, en `ZonaHorariaConfig.ZONA_GIMNASIO`) y todo "hoy" sale
del `Clock` de `ZonaHorariaConfig`, no de la JVM. Por eso no hay que agregar `TZ` en Render.
Lo que sí rompe esto es un `LocalDate.now()` sin argumento en código nuevo: vuelve a
preguntarle la fecha a la JVM, y desde las 21:00 de Argentina eso ya es el día siguiente.

**Cambiar `CORS_ALLOWED_ORIGINS` importa solo para el navegador.** La app de
escritorio no es un browser y no aplica CORS; la web sí, y si el origen no está
en la lista el login falla de una forma poco obvia (el request ni sale).

**Refresh tokens: un pendiente conocido, decidido el 2026-09-25.** No se hace por
ahora, a propósito:
- *No se detecta el reuso de un refresh token ya rotado.* Cerrar todas las sesiones de la
  cuenta cuando llega uno revocado tiene un falso positivo concreto: dos pestañas que
  refrescan casi a la vez (el front serializa el refresh dentro de una pestaña, no entre
  pestañas), y la segunda desloguearía al usuario de todo.

Las tablas `refresh_tokens` y `cliente_refresh_tokens` sí se limpian solas:
`LimpiezaRefreshTokensService` + `LimpiezaRefreshTokensScheduler` borran a diario a las
03:00 AR los tokens vencidos hace más de 7 días (V9).

---

## 7. La web publicada en Vercel (ticket B8 del front)

Publicada el 2026-09-26 en `https://gimnasioathletics.vercel.app` (plan Hobby,
producción desde `master` del front). La web le pide el API a su propio dominio
y `vercel.json` reenvía `/api/*` a Render, así la cookie de refresh es del
dominio de la web y Safari no la bloquea. Vercel solo sirve la web: todos los
datos siguen yendo a Render y a Supabase. **Es un MVP**: el plan Hobby de Vercel es
para uso no comercial.

**Hecho (2026-09-24): el límite de intentos de login por IP.** Antes usaba
`getRemoteAddr()` a secas, y se asumía que detrás de Render eso era la IP del
balanceador, compartida por todos. Ahora `RateLimitFilter` toma la IP de
`X-Forwarded-For`, contando `RATE_LIMIT_TRUSTED_PROXIES` entradas desde la
derecha (las de la izquierda las puede escribir cualquiera), y si no hay header
usa `getRemoteAddr()`.

**Arreglado (2026-10-23): el límite se salteaba escribiendo la ruta de otra
forma.** El filtro comparaba `getRequestURI()`, la ruta cruda, pero Spring MVC
resuelve la decodificada: `POST /api/v1/usuarios/%6cogin` llegaba al login sin
estar en la lista de rutas limitadas, y cada variante (`%6C`, `;x=1`, `//`)
tenía su propio cupo. Medido en producción: con `/login` el sexto intento dio
429 y en el mismo minuto `/%6cogin` siguió respondiendo 401 ocho veces más.
Ahora la ruta se normaliza antes de comparar (`rutaNormalizada`, con
`UrlPathHelper`) y todas las variantes comparten el cupo. Para verificarlo
después de un despliegue: 6 intentos a `/login` y uno a `/%6cogin` en el mismo
minuto; el último tiene que dar 429.

**Medido en producción el 2026-09-26**, con logins fallidos contra un email que
no existe:

| Prueba | Resultado | Qué quiere decir |
|---|---|---|
| Directo a Render, `X-Forwarded-For` falso distinto en cada intento | 429 al sexto | La clave es la IP real; el header del cliente no la cambia |
| Por Vercel, `X-Forwarded-For` falso | Nunca 429, aunque sea fijo | Vercel pisa el header: tampoco se puede elegir cupo |
| Por Vercel, sin header | Casi nunca 429 | La clave es la IP de salida de Vercel, que rota entre unas pocas |
| Por Vercel, `Origin` de la web | 401 (pasa el CORS) | Spring ve el pedido como del mismo origen (ver punto 2) |
| Directo a Render, `Origin` de la web | 403 "Invalid CORS request" | La web todavía no estaba en `CORS_ALLOWED_ORIGINS` |

Que el CORS vea el mismo origen detrás de Vercel dice que en Render se procesan
los `X-Forwarded-*` aunque la app no lo configure: Spring Boot detecta la
plataforma y activa solo `server.forward-headers-strategy`. Todo indica que eso
también explica el rate limit: Tomcat ya consume la entrada de `X-Forwarded-For`
que corresponde al cliente directo de Render, y detrás de Vercel ese cliente es
Vercel. La IP del usuario no llega a la posición que lee el filtro.

**Pendiente, para cuando se suba en serio** (decisión del dueño el 2026-09-26: no
bloquea el MVP):

1. **El rate limit detrás de Vercel agrupa por IP de Vercel, no por usuario.** Los
   usuarios de la web comparten unos pocos cupos de 5 intentos por minuto: un
   socio que se equivoca cinco veces puede bloquear un minuto el login de otro.
   `RATE_LIMIT_TRUSTED_PROXIES` **queda en `1`**: pasarlo a `2` (lo que decía
   este punto antes de medir) no se probó, pero por lo de arriba lo esperable es
   que no cambie nada. Si se quiere confirmar, se cambia y se repite la prueba
   "por Vercel, sin header". El arreglo:
   - un log temporal en `RateLimitFilter` para ver qué headers le llegan de
     verdad por Vercel (`X-Real-IP`, `X-Vercel-Forwarded-For`, `Forwarded`...);
   - leer la IP del usuario del que corresponda;
   - fijar `server.forward-headers-strategy` a mano, para no depender de la
     detección automática.

   Limitación que sigue aceptada: un header que Render deja pasar tal cual
   también lo puede escribir quien llame directo a `*.onrender.com`, salteando
   Vercel.
2. **`CORS_ALLOWED_ORIGINS=http://localhost:5173,https://gimnasioathletics.vercel.app`**
   (al 2026-09-26 todavía sin cargar). Hoy el login desde la web anda sin esto,
   por lo de arriba, pero depende de esa detección automática: si Spring deja de
   procesar `X-Forwarded-Host`, el login da **403 "Invalid CORS request"**. Si
   aparece ese 403, es esto. `localhost:5173` queda para `pnpm dev:prod` (la web
   local contra producción).
3. **`REFRESH_COOKIE_SAMESITE=Lax`**: cargada (el 2026-10-23 la cookie ya
   salía con `SameSite=Lax`), y desde ese día es también el default del código,
   así que un servicio recreado sin la variable queda igual. `None` era para web
   y API en dominios distintos; detrás del proxy son el mismo sitio, y `Lax` suma
   protección contra CSRF. `REFRESH_COOKIE_SECURE` sigue en `true`.
4. **Cold start: decidido el 2026-09-25**, un cron externo que le pegue a `/ping`
   cada ~10 minutos, directo a `*.onrender.com` y no a la web. Lo arma el dueño.
   En el plan gratis la primera petición después de dormir tardó más de 90
   segundos (medido el 2026-09-24), y detrás de Vercel puede cortarse antes. Con
   el servicio despierto también corre el job de medianoche (§6), y como `/ping`
   no toca la base, no genera consultas de más.

---

## 8. Backups de la base

`.github/workflows/backup-base.yml` saca un `pg_dump` de producción todos los días a
las 03:00 (Argentina). Verifica que el archivo traiga los datos de las tablas, lo cifra
con AES-256 y lo guarda como artifact del run durante **30 días**. Es gratis: en un
repo público los minutos de Actions no se cobran, y en uno privado el backup usa ~2 de
los 2000 minutos del mes.

**Puesta en marcha (una sola vez):**

1. En GitHub → Settings → Secrets and variables → Actions, cargá dos secrets:
   - `SUPABASE_DB_URL`: la URI del **Session pooler** con el usuario dueño
     (`postgresql://postgres.<ref>:<clave>@aws-0-<región>.pooler.supabase.com:5432/postgres`).
     No sirve la URL JDBC ni el usuario `gimnasio_runtime`: aunque tiene `BYPASSRLS` desde V10, `pg_dump --schema=public` incluye `flyway_schema_history` y `gimnasio_runtime` no tiene permiso `SELECT` sobre esa tabla.
   - `BACKUP_PASSPHRASE`: generala con `openssl rand -base64 32` y **guardala también
     en un gestor de contraseñas**. Si se pierde, los backups no se pueden abrir.
2. El cron de GitHub corre **solo en la rama por defecto** (`master`): el backup arranca
   recién cuando el workflow se mergea.
3. Corrélo una vez a mano (Actions → "Backup de la base" → Run workflow) y hacé el
   simulacro de restauración de abajo. Un backup que nunca se restauró no está probado.

**Restaurar:**

1. Actions → el run del día que querés → Artifacts → bajá el zip y descomprimilo.
2. Descifrá: `gpg --decrypt --output backup.dump backup-AAAA-MM-DD.dump.gpg` (pide la
   passphrase).
3. Restaurá **en una base vacía**, nunca encima de producción sin pensarlo:
   `pg_restore --no-owner --no-privileges -d "<URI de la base destino>" backup.dump`.
   Para el simulacro, una base local nueva creada con el superusuario `postgres` alcanza.
   Si de verdad hay que pisar producción, primero un backup del estado actual, y después
   `--clean --if-exists`, que **borra** lo que haya en la base destino.

**Cosas que conviene saber:**

- Si un run falla, GitHub le manda un mail a quien tocó el cron por última vez.
- **En un repo público, GitHub apaga los workflows programados después de 60 días sin
  actividad en el repo.** Si el repo queda quieto, el backup deja de correr sin hacer
  ruido: un commit cualquiera, o reactivarlo desde la pestaña Actions, lo vuelve a
  prender.
- El dump es solo el esquema `public`. Lo demás (`auth`, `storage`, ...) es de Supabase
  y la app no lo usa.
- La ida y vuelta (dump → cifrado → descifrado → mismas filas que la base) se verificó
  en local el 2026-11-24 contra `gym_api_local`. La restauración en una base vacía queda
  para el simulacro del paso 3: el usuario local de la app no puede crear bases.
