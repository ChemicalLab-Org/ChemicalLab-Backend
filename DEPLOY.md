# Guía de despliegue de ChemicalLab

El despliegue del piloto usa planes gratuitos (valores medidos en [El despliegue real](#el-despliegue-real-medido-el-6-de-diciembre-de-2026)):

| Pieza | Servicio | Región | Definición |
| --- | --- | --- | --- |
| Backend (Spring Boot, Docker) | Servicio web gratuito de Render | Ohio | [render.yaml](render.yaml) |
| PostgreSQL | Neon, plan gratuito | AWS US East (Ohio), `aws-us-east-2` | `tools/neon-inicializar.ps1` |
| Frontend (Angular) | Sitio estático gratuito de Render | Global | `render.yaml` y `DEPLOY.md` del repositorio frontend |

**La guía paso a paso está en [docs/despliegue-render-neon.md](docs/despliegue-render-neon.md).** Cubre el orden de arranque, las variables de entorno, la inicialización de la base, el arranque en frío y cómo despertar el servicio antes de clase.

## El despliegue real, medido el 6 de diciembre de 2026

Backend en Render gratuito (Docker, 0,1 CPU y 512 MB, Ohio; rama `develop`, commit `87eead8`) y Neon gratuito (AWS US East 2, Ohio; Postgres 18).

| Indicador | Valor medido |
| --- | --- |
| Arranque en frío hasta el primer `/api/health` 200, tres veces con el servicio dormido | **114,4 · 114,5 · 115,4 s** |
| De ello, arranque de Spring Boot según los registros de Render | 99,5–102,0 s |
| `/api/health` en caliente, mediana de cada medición (tres lecturas) | 178–200 ms |
| Neon, de la creación del proyecto a las 05:12 del 6 de diciembre | 6 ciclos de arranque y suspensión; 1,49 CU-h; base de ≈38 MB |

**Despierta el servicio al menos 5 minutos antes de clase**: un acceso con el backend dormido espera casi 2 minutos.

Límites del plan gratuito que conviene tener presentes:

- El backend se suspende tras 15 min sin tráfico y Neon tras 5 min. Mientras el backend está despierto, sus tareas periódicas mantienen la base activa.
- Render gratuito no admite escalado, SSH, trabajos puntuales ni discos persistentes. En la consulta, **Metrics** solo mostró la red: no se obtuvo CPU ni memoria.
- La retención del historial de Neon es de 6 horas, que es el alcance de la restauración a un punto en el tiempo. No sustituye las copias de seguridad.
- 0,1 CPU **no es fiable para una clase** según las mediciones locales de [Plazos para entornos lentos](#plazos-para-entornos-lentos). En Render no se midieron inicios de sesión ni la pizarra.

Son tres mediciones de un mismo día, no una serie periódica. Detalle en [la medición de diciembre](docs/software-verde-medicion-2026-12.md#despliegue-real-en-render-y-neon-6-de-diciembre-de-2026).

## Resumen del orden de arranque

1. Crear el proyecto de Neon en Ohio y anotar el host directo, sin `-pooler`.
2. Desde el equipo del operador, con el JAR del commit que se desplegará, ejecutar `pwsh tools/neon-inicializar.ps1`. Crea el esquema, aplica los contratos de `security/` y `db/runtime` (de `evaluation-v1` a `subscriptions-v3`), publica los acuerdos y crea el primer administrador con contraseña temporal.
3. Crear el Blueprint del backend en Render. Render pide `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` y `APP_CORS_ALLOWED_ORIGINS`, y genera `APP_JWT_SECRET`.
4. Comprobar `GET /api/health`, que debe devolver `{"status":"UP"}`.
5. Crear el Blueprint del frontend con `CHEMICALLAB_API_ORIGIN`.
6. Poner el origen del sitio estático en `APP_CORS_ALLOWED_ORIGINS` e iniciar sesión como administrador para cambiar la contraseña temporal.

## Reglas que se mantienen

- **Perfil `prod` obligatorio.** Exige URL `jdbc:postgresql://` y credenciales externas, rechaza la clave JWT de desarrollo y bloquea demos aunque `APP_DEMO_ENABLED=true`. Sin perfil explícito también se aplica producción.
- **Esquema.** En Render, `SPRING_JPA_HIBERNATE_DDL_AUTO=validate`. Los contratos SQL se aplican antes de cada despliegue con `tools/neon-aplicar-sql.ps1`, que registra cada archivo con su SHA-256 y se niega a reaplicar un archivo modificado. No usar `create`.
- **Primer administrador.** Solo mediante el bootstrap explícito que ejecuta `neon-inicializar.ps1` en local. Las variables `APP_BOOTSTRAP_ADMIN_*` no se definen en Render. Si ya existe un administrador, el bootstrap no crea otro ni sobrescribe su contraseña. Detalles en [configuración segura](docs/configuracion-segura.md).
- **Demos.** `docente` y `EST0001` solo existen bajo `dev`/`test` con `APP_DEMO_ENABLED=true`.
- **CORS.** `APP_CORS_ALLOWED_ORIGINS` debe coincidir exactamente con el origen del frontend: `https://`, sin barra final. Admite varios separados por comas.
- **JWT.** Si se regenera `APP_JWT_SECRET`, se cierran todas las sesiones. Para generarlo a mano, ver [configuración segura](docs/configuracion-segura.md).

## Recursos del servicio

`render.yaml` fija la JVM, el pool de Hikari y los hilos de Tomcat con los valores mínimos medidos en un contenedor de 512 MB, el límite del plan gratuito. Las mediciones están en [docs/software-verde-medicion-2026-12.md](docs/software-verde-medicion-2026-12.md#criterio-28-backend-en-512-mb). En `application-prod.properties`, los valores por omisión de `DB_POOL_*` y `API_DOCS_ENABLED` conservan el comportamiento anterior para otros despliegues.

## Plazos para entornos lentos

Con una cuota de CPU muy baja (el plan gratuito de Render anuncia 0,1 CPU) el kernel estrangula la JVM: el hash Argon2id de un inicio de sesión deja sin CPU a los demás hilos y los plazos de transacción de 2 y 3 s vencen antes de que la base conteste. Como la evidencia de auditoría es obligatoria y falla cerrada, el resultado es una respuesta 503 `AUDIT_UNAVAILABLE` o un 500, aunque la contraseña sea correcta. Los plazos son ahora propiedades con variable de entorno. **Los valores por omisión son exactamente los anteriores**, pensados para una base local.

| Variable de entorno | Propiedad | Por omisión | Valor medido (0,1 y 0,25 CPU) |
|---|---|---|---|
| `APP_TIMEOUT_AUTH_LIMITS_TX_SECONDS` | `app.timeouts.auth-limits-tx-seconds` | 3 | 20 |
| `APP_TIMEOUT_AUTH_LIMITS_STATEMENT_MS` | `app.timeouts.auth-limits-statement-ms` | 1500 | 15000 |
| `APP_TIMEOUT_AUTH_LIMITS_LOCK_MS` | `app.timeouts.auth-limits-lock-ms` | 1000 | 10000 |
| `APP_TIMEOUT_AUDIT_REJECTION_TX_SECONDS` | `app.timeouts.audit-rejection-tx-seconds` | 2 | 15 |
| `APP_TIMEOUT_AUDIT_REJECTION_LOCK_MS` | `app.timeouts.audit-rejection-lock-ms` | 250 | 5000 |
| `APP_TIMEOUT_AUDIT_REJECTION_STATEMENT_MS` | `app.timeouts.audit-rejection-statement-ms` | 1500 | 10000 |
| `APP_TIMEOUT_SESSION_REVALIDATE_SECONDS` | `app.timeouts.session-revalidate-seconds` | 2 | 15 |

### Valores para pegar en Render a 0,1 CPU (plan gratuito)

En **Environment** del servicio, añade exactamente estas siete variables. Son los valores con los que se midieron los 50 inicios de sesión a 0,1 CPU de la tabla de abajo (25 por serie, 2 series, todos con respuesta 200):

```
APP_TIMEOUT_AUTH_LIMITS_TX_SECONDS=20
APP_TIMEOUT_AUTH_LIMITS_STATEMENT_MS=15000
APP_TIMEOUT_AUTH_LIMITS_LOCK_MS=10000
APP_TIMEOUT_AUDIT_REJECTION_TX_SECONDS=15
APP_TIMEOUT_AUDIT_REJECTION_LOCK_MS=5000
APP_TIMEOUT_AUDIT_REJECTION_STATEMENT_MS=10000
APP_TIMEOUT_SESSION_REVALIDATE_SECONDS=15
```

Para 0,25 CPU se midieron **los mismos valores** (25/25 inicios correctos y 10/10 rondas completas); no hay un juego distinto para 0,25 CPU. Dos advertencias para 0,1 CPU: el inicio de sesión más lento medido fue de 18,8 s, cerca del plazo de 20 s de `APP_TIMEOUT_AUTH_LIMITS_TX_SECONDS`, y no se probaron valores mayores; y en una de las dos series la entrega de la pizarra en tiempo real falló en todas las rondas aunque los inicios de sesión no fallaron. Estas variables evitan los 500/503 de los inicios de sesión, **no hacen fiable 0,1 CPU para una clase completa**.

Ampliar un plazo no relaja ninguna defensa: no cambia Argon2id, ni la verificación doble, ni los límites de intentos, ni el carácter obligatorio de la auditoría. Solo da más tiempo a la base antes de rendirse.

**Qué se midió** (contenedor `eclipse-temurin:17-jre` con `--memory=512m`, variables de `render.yaml`, `JAVA_TOOL_OPTIONS=-Xmx300m -XX:+UseSerialGC -XX:TieredStopAtLevel=1`, JVM ya arrancada, PostgreSQL 18 local en lugar de Neon; `tools/measure-login-slow.py`). Cinco rondas de 2 y de 3 alumnos que inician sesión a la vez y luego abren la pizarra compartida:

| CPU | Plazos | Inicios de sesión correctos | Mediana / máximo con 2 | Mediana / máximo con 3 | Rondas completas (sesión + pizarra + trazo) |
|---|---|---|---|---|---|
| 0,5 | por omisión | 25/25 | 1,0 s / 1,4 s | 1,6 s / 2,6 s | 10/10 |
| 0,25 | por omisión | 11/25 (14 respuestas 500 de 3,1 a 3,7 s) | 2,3 s / 3,7 s | 3,4 s / 3,7 s | 5/10 |
| 0,25 | ampliados | 25/25 | 1,8 s / 2,9 s | 3,0 s / 5,9 s | 10/10 |
| 0,1 | ampliados, 1.ª serie | 25/25 | 5,3 s / 9,2 s | 8,8 s / 14,0 s | 10/10 |
| 0,1 | ampliados, 2.ª serie | 25/25 | 7,0 s / 12,9 s | 10,3 s / 18,8 s | **0/10**: la pizarra se abrió, pero el trazo del docente no llegó a ningún alumno en 30 s |

Conclusiones: (1) con 0,25 CPU y los plazos por omisión el fallo se reproduce; (2) con los plazos ampliados los inicios de sesión dejan de fallar a 0,25 y a 0,1 CPU; (3) **0,1 CPU no es fiable para una clase**: los inicios de sesión tardan entre 4,7 y 18,8 s y en una de las dos series la entrega en tiempo real falló en todas las rondas (no se determinó la causa); (4) **el mínimo medido que es fiable es 0,25 CPU con los plazos ampliados, y 0,5 CPU con los plazos por omisión**. En 0,1 CPU el arranque en frío del contenedor local tardó 243–255 s; en Render real se midieron 114–115 s.

**No se midió:** Neon real (latencia de red, reanudación del cómputo suspendido), el reparto real de CPU de Render (no documenta si admite ráfagas), tamaños de clase mayores que 3 inicios simultáneos con esta herramienta, ni la suite completa del backend.

Si el servicio queda en 0,1 CPU, usa la columna «Medido» como punto de partida, comprueba en un ensayo con `tools/measure-login-slow.py` o con alumnos reales y espera inicios de sesión de varios segundos. Si no hay margen, el plan de Render con 0,5 CPU es la opción medida como fiable.

### Validación de archivos

Cada captura de pizarra que se guarda o se descarga, y cada material que se sube, se valida en un proceso Java aparte. Con 0,1 CPU ese proceso no terminaba en los 15 s fijos y la descarga fallaba aunque la captura estuviera guardada. La validación no se omite ni se guarda en caché; ahora tiene plazo, espera de turno y procesos simultáneos configurables:

| Variable de entorno | Por omisión | Límites | Render a 0,1 CPU (ya en `render.yaml`) |
|---|---|---|---|
| `APP_FILE_VALIDATION_TIMEOUT_SECONDS` | 15 | 1-90 | 60 |
| `APP_FILE_VALIDATION_WAIT_SECONDS` | 10 | 0-30 | 25 |
| `APP_FILE_VALIDATION_SLOTS` | 2 | 1-4 | 1 |

Un valor fuera de los límites impide arrancar. Con un solo proceso a la vez no se duplica la memoria. Quienes piden a la vez la misma captura comparten la validación en curso. Si el turno no llega o el proceso no termina, la respuesta es 503 y la pantalla reintenta; el archivo nunca se entrega sin validar. El aviso del registro es `File validation did not finish: ...`.

**Qué se midió** (contenedor de 512 MB sin swap, `-Xmx300m -XX:+UseSerialGC -XX:TieredStopAtLevel=1`, 0,1 CPU, captura de 2400×1500, PostgreSQL 18 local):

| Caso | Antes | Ahora |
|---|---|---|
| Una descarga (3 seguidas) | 3 de 3 fallan: 400 a los 15,5-16,8 s | 3 de 3 correctas en 9,6-10,5 s |
| Docente y 2 alumnas, misma captura | fallan las 3 (400 y 503) | correctas en 16,5-16,8 s |
| Finalizar una pizarra | 400 a los 17,5 s | correcto en 15,3 s |
| Pico de memoria, capturas normales | 425 MB | 437 MB |
| Pico de memoria, imagen de 16 MP (rechazada) | no llegó a procesarse | 485 MB |

Con la máquina de medición cargada, cada descarga tardó 17,7-26,3 s y, de tres capturas **distintas** pedidas a la vez, una recibió 503 a los 32 s. El margen de memoria con una imagen de 16 MP es de solo 27 MB. Bajar el montón a `-Xmx160m` apenas lo mejora (475 MB), por lo que no se recomienda. No se midió en Render ni contra Neon.

### Diagnóstico de un fallo de auditoría

Cuando la evidencia obligatoria no se confirma, el backend registra una línea de aviso con la clase de la excepción, la causa raíz y el SQLSTATE, sin datos del usuario ni de la petición: `Required audit evidence not persisted: exception=... root=... sqlState=...`. `sqlState=none` junto a `TransactionException` indica que venció el plazo de la transacción (falta de CPU), no que la base rechazara la sentencia. Se sigue respondiendo con `AuditUnavailableException`.

### Intentos fallidos por fallos de infraestructura

Los contadores de intentos de inicio de sesión y de cambio de contraseña se reservan y confirman antes de verificar la cuenta. Antes, un 500 o 503 causado por la base o la auditoría dejaba consumido el intento. Ahora, si la petición termina en un fallo de infraestructura (una lista cerrada de excepciones de base de datos, transacción y auditoría), el backend devuelve los contadores que esa misma petición había consumido. Nunca se devuelven con 400, 401, 409 ni 429, ni los de un fallo del propio almacén de contadores. La devolución es de mejor esfuerzo y no abre el límite: si falla, el intento queda consumido como antes.

### Pool de Hikari y la suspensión de Neon

Neon suspende su cómputo tras 5 minutos sin actividad. Los valores de `render.yaml` (`DB_POOL_MIN_IDLE=0`, `DB_POOL_IDLE_TIMEOUT_MS=120000`) hacen que el pool cierre sus conexiones ociosas a los 2 minutos, antes de la suspensión, así que tras ella no quedan conexiones muertas en el pool y la primera petición abre una nueva. Se recomienda mantenerlos. Los valores por omisión del perfil (`min-idle=10`, `idle-timeout=600000`) mantendrían conexiones abiertas más de 5 minutos y podrían entregar una que Neon ya cerró; Hikari la validaría antes de entregarla, pero cada validación fallida cuesta tiempo con la CPU estrangulada.

| Variable | Por omisión | Recomendado en Render + Neon | Razón |
|---|---|---|---|
| `DB_POOL_MIN_IDLE` | 10 | 0 (ya en `render.yaml`) | Sin conexiones ociosas que la suspensión pueda dejar muertas. |
| `DB_POOL_IDLE_TIMEOUT_MS` | 600000 | 120000 (ya en `render.yaml`) | Menor que los 5 min de Neon. |
| `DB_POOL_MAX_LIFETIME_MS` | 1800000 | sin cambio | No interviene mientras las conexiones ociosas se cierran a los 2 min. |
| `DB_POOL_KEEPALIVE_MS` | 0 (desactivado) | sin cambio | Un keepalive mantendría despierto el cómputo de Neon y anularía la suspensión que se busca. |
| `DB_POOL_CONNECTION_TIMEOUT_MS` | 30000 | sin cambio | Cubre la reanudación del cómputo; bajarlo convertiría un arranque lento en un error. |

Estas recomendaciones se deducen de la configuración de Hikari y de lo que documenta Neon; **no se probaron contra un Neon real**, solo contra un PostgreSQL local, que no se suspende.

## Desarrollo local

Sin variables, el perfil `dev` usa PostgreSQL local y el puerto 8080. Render inyecta `PORT` (10000 por omisión) y la aplicación lo lee con `server.port=${PORT:8080}`.

Esta guía no sustituye las copias de seguridad, la restauración ni una revisión de infraestructura antes de un uso que no sea el piloto.
