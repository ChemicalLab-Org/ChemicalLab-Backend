# Despliegue gratuito en Render (Ohio) y Neon

Guía del 5 de diciembre de 2026 para desplegar ChemicalLab con:

- el backend como servicio web Docker gratuito de Render en Ohio ([render.yaml](../render.yaml));
- PostgreSQL en Neon, región AWS US East (Ohio), `aws-us-east-2`, plan gratuito;
- el frontend como sitio estático gratuito de Render ([render.yaml del frontend](https://github.com/ChemicalLab-Org/ChemicalLab-Frontend/blob/develop/render.yaml)).

Las cuentas, contraseñas y conexiones de repositorio las crea el operador. Ningún secreto se guarda en archivos del repositorio. Los límites de los planes gratuitos y sus fuentes están en [proveedores-energia-render-neon.md](proveedores-energia-render-neon.md). Render advierte que sus instancias gratuitas no son para producción: este despliegue sirve para el piloto.

## Orden de arranque

1. **Neon.** Crea el proyecto y la base, y anota el host directo.
2. **Inicialización desde tu equipo.** Ejecuta `tools/neon-inicializar.ps1`. Crea el esquema y aplica los contratos SQL. Publica los acuerdos y crea el primer administrador.
3. **Backend en Render.** Crea el Blueprint del backend, con `APP_CORS_ALLOWED_ORIGINS` provisional, y espera a que `/api/health` responda `UP`.
4. **Frontend en Render.** Crea el Blueprint del frontend con el origen del backend.
5. **CORS.** Sustituye `APP_CORS_ALLOWED_ORIGINS` por el origen del sitio estático. Render redespliega el backend.
6. **Primer ingreso.** Entra como administrador y cambia la contraseña temporal.

El backend arranca siempre con `ddl-auto=validate`: si falta un contrato o una tabla, se detiene en lugar de modificar la base.

## 1. Neon

1. Crea un proyecto en [Neon](https://neon.com/) con la región **AWS US East (Ohio)**. Es la misma zona que Render Ohio, lo que evita tráfico entre regiones en cada consulta.
2. Crea una base `chemicallab` con su rol propietario.
3. En **Connect**, desactiva *Connection pooling* y anota tres datos:
   - el host directo, `ep-…us-east-2.aws.neon.tech`, sin `-pooler`;
   - el nombre de la base;
   - el rol.
   La contraseña no se anota en ningún archivo.

Usa el host directo para la inicialización y también para el backend. El pooler de Neon es PgBouncer en modo transacción, que no sirve para DDL. El backend abre como máximo el pool medido, así que no necesita el pooler. El pooler no se probó con el backend.

## 2. Inicialización desde tu equipo

Requisitos: Java 17, `psql` 16 o superior, Python 3.10 o superior y la carpeta privada de documentos de acuerdos. Compila el JAR del **mismo commit** que vas a desplegar:

```powershell
./mvnw -q clean package -DskipTests
```

En una sesión nueva de PowerShell (las variables viven solo en esa sesión):

```powershell
$env:PGHOST = 'ep-xxxx.us-east-2.aws.neon.tech'
$env:PGDATABASE = 'chemicallab'
$env:PGUSER = 'chemicallab_owner'
$env:PGSSLMODE = 'require'
$env:PGPASSWORD = Read-Host 'Contraseña de Neon' -MaskInput
$env:CL_ADMIN_USERNAME = 'AdminGeneral'
$env:CL_ADMIN_PASSWORD = Read-Host 'Contraseña TEMPORAL del administrador' -MaskInput
pwsh tools/neon-inicializar.ps1 -Jar target/chemical-lab-backend-0.0.1-SNAPSHOT.jar -DocumentosAcuerdos <carpeta-de-acuerdos> -Psql psql
```

El script:

1. Comprueba que la base esté vacía o preparada por él mismo.
2. Arranca el JAR en local con `ddl-auto=update` contra Neon para crear las tablas. Se detiene en el punto de migración esperado, porque faltan los contratos de auditoría y almacenamiento.
3. Aplica con `tools/neon-aplicar-sql.ps1`, en este orden, `security/t07b-storage.sql`, `security/t08-audit.sql` y los quince contratos de `db/runtime`, de `evaluation-v1` a `subscriptions-v3`. Guarda cada archivo con su SHA-256 en `deploy_ledger.applied`.
4. Publica el catálogo de acuerdos con `tools/publish-local-agreements.py`.
5. Arranca el JAR con `ddl-auto=validate` para crear el administrador con contraseña temporal y le da autoridad de plataforma.
6. Muestra el estado y retira `CL_ADMIN_PASSWORD` de la sesión.

Si se interrumpe, se puede volver a ejecutar: omite lo ya aplicado. Después de una actualización con un contrato nuevo, ejecuta `pwsh tools/neon-aplicar-sql.ps1 -Comprobar` y luego sin `-Comprobar`, **antes** de desplegar el nuevo backend.

## 3. Backend en Render

1. En Render, **New → Blueprint** y conecta el repositorio `ChemicalLab-Backend`. El Blueprint toma la rama `main`: fusiona antes `develop` en `main` o cambia `branch` en `render.yaml`.
2. Render pide los valores marcados con `sync: false`:

| Variable | Valor |
| --- | --- |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://<host directo>:5432/chemicallab?sslmode=require` |
| `SPRING_DATASOURCE_USERNAME` | El rol de Neon |
| `SPRING_DATASOURCE_PASSWORD` | La contraseña de Neon |
| `APP_CORS_ALLOWED_ORIGINS` | Provisional: `https://chemicallab-web.onrender.com`. Se corrige en el paso 5. |

3. `APP_JWT_SECRET` lo genera Render (256 bits en Base64). Si lo regeneras, se cierran todas las sesiones.
4. El resto de variables están fijadas en `render.yaml`:

| Variable | Valor | Motivo |
| --- | --- | --- |
| `SPRING_PROFILES_ACTIVE` | `prod` | Exige URL y credenciales externas y una clave JWT |
| `JAVA_TOOL_OPTIONS` | Ver `render.yaml` | Mínimo medido para 512 MB |
| `DB_POOL_MAX`, `DB_POOL_MIN_IDLE`, `DB_POOL_IDLE_TIMEOUT_MS` | Ver `render.yaml`, `0` y `120000` | Pool medido. Cierra las conexiones ociosas a los 2 min. |
| `HTTP_MAX_THREADS` | Ver `render.yaml` | Hilos medidos para la clase de 30 alumnos |
| `API_DOCS_ENABLED` | `false` | Sin Swagger en el piloto |
| `SPRING_JPA_HIBERNATE_DDL_AUTO` | `validate` | El esquema lo gestiona la inicialización |
| `APP_AGREEMENTS_ENABLED` | `true` | Acuerdos del piloto |
| `APP_SUBSCRIPTIONS_*` | Acceso activo, modo `DISABLED`, pagos desactivados | Sin cobros en el piloto |

5. Cuando termine el despliegue, abre `https://chemicallab-api.onrender.com/api/health`. Debe responder `{"status":"UP"}`. Es una sonda de vida pública que no consulta la base: la conexión con Neon se comprueba al iniciar sesión. Si el nombre `chemicallab-api` está ocupado, Render asigna otro: usa el que muestre el panel en los pasos siguientes.

`APP_AUTH_TRUSTED_PROXIES` queda vacío. Render no publica los rangos de su proxy, así que todas las peticiones comparten el origen efectivo del proxy. El límite por origen es de 300 intentos cada 15 minutos para todo el servicio. Basta para una clase de 31 inicios de sesión, pero no para varias clases a la vez ([límites](seguridad/02-04-login-contrasenas.md#límites-compartidos)).

## 4. Frontend en Render

1. **New → Blueprint** con el repositorio `ChemicalLab-Frontend`, rama `main`.
2. Render pide `CHEMICALLAB_API_ORIGIN`: el origen del backend, por ejemplo `https://chemicallab-api.onrender.com`, sin `/api` ni barra final.
3. La construcción ejecuta `npm ci && npm run build:render` y publica `dist/chemical-lab-frontend/browser`. Los JS y CSS con hash se sirven con caché de un año. `index.html` se revalida en cada visita.

## 5. CORS y primer ingreso

1. En el servicio `chemicallab-api`, cambia `APP_CORS_ALLOWED_ORIGINS` al origen exacto del sitio estático, por ejemplo `https://chemicallab-web.onrender.com`, y guarda. Render redespliega.
2. Abre el sitio estático, entra con el administrador y cambia la contraseña temporal.

## Arranque en frío y cómo despertar antes de clase

El servicio gratuito de Render se suspende tras **15 minutos sin tráfico entrante**. Los mensajes WebSocket de conexiones abiertas cuentan como tráfico. Al volver a recibir una petición, Render tarda «alrededor de un minuto» según su documentación, más el arranque de la JVM. En el contenedor de 512 MB medido, la configuración de `render.yaml` tardó 34 s en estar lista con 1 CPU. **Con una cuota estricta de 0,1 CPU, el límite del plan gratuito, el arranque en frío medido fue de 257 s (≈4,3 min) con la configuración de `render.yaml`, y de 42,5 s con 0,5 CPU.** Neon suspende su cómputo tras 5 minutos sin actividad y se reactiva en unos cientos de milisegundos.

**Antes de clase**, entre 5 y 10 minutos antes, haz una de estas dos cosas:

- abre la página de inicio de sesión del sitio estático: el frontend envía **una sola** petición a `/api/health` para despertar el backend mientras escribes la contraseña;
- o ejecuta desde cualquier equipo:

```powershell
python tools/supervision-verde.py https://chemicallab-api.onrender.com --solo-despertar
```

**No** programes pings periódicos para mantenerlo despierto. Gastan horas gratuitas (750 h al mes por espacio de trabajo) y cómputo fuera de clase. Un arranque cuesta unos 25 s de CPU del proceso con la configuración de `render.yaml`, lo mismo que ≈4,4 h de reposo vacío del backend ([decisiones](decisiones-verdes.md)).

**Al terminar la clase**, pide a docentes y alumnos que cierren la pizarra o la pestaña. Mientras una pizarra siga abierta, los latidos WebSocket mantienen el servicio despierto. Con todo cerrado, el servicio se suspende a los 15 minutos y Neon a los 5 minutos de cerrarse la última conexión del pool (el pool las cierra a los 2 minutos). Neon no documenta si una conexión abierta e inactiva impide la suspensión.

Un trabajo interno limpia los contadores de inicio de sesión cada minuto mientras el backend está despierto. Por eso Neon no se suspende antes que Render.

## Comprobación de CPU antes de la primera clase

Con una cuota **estricta** de 0,1 CPU, en el contenedor de prueba el inicio de sesión tardó entre 2,5 y 3,5 s y a veces superó el plazo de transacción de 3 s (respuesta 500 o 503). La preparación de una clase de 30 alumnos no llegó a completarse. Con 0,5 CPU la clase completa respondió siempre en menos de 1 s. Render no documenta si su 0,1 CPU admite ráfagas, así que hay que comprobarlo en el servicio real:

1. Con el servicio dormido (más de 15 minutos sin uso), ejecuta `python tools/supervision-verde.py <origen> --registro arranques.jsonl` y anota `primeraRespuestaS`.
2. Inicia sesión desde tres navegadores distintos casi a la vez y anota si alguno recibe un error.
3. En **Metrics** de Render, mira la CPU durante esos inicios de sesión.

Si el arranque supera unos 2 minutos o algún inicio de sesión falla, el plan gratuito no basta para una clase. Las alternativas son un plan de Render con al menos 0,5 CPU, que es una decisión de costo del operador, o revisar con su propia evaluación de seguridad la verificación doble Argon2id + BCrypt ([decisiones](decisiones-verdes.md#optimizaciones-identificadas-y-no-aplicadas)). No se deben relajar los parámetros de Argon2id. Los plazos de transacción de autenticación y auditoría sí son configurables por variable de entorno (por omisión no cambian); con ellos ampliados, los inicios de sesión dejaron de fallar a 0,25 y 0,1 CPU, pero 0,1 CPU siguió sin ser fiable para una clase completa. Valores y mediciones: [DEPLOY.md, «Plazos para entornos lentos»](../DEPLOY.md#plazos-para-entornos-lentos).

## Supervisión periódica

`tools/ci/supervision-verde.yml` es la plantilla del workflow. Para activarlo, cópiala a `.github/workflows/supervision-verde.yml` desde una cuenta con permiso para publicar workflows. Ejecuta `tools/supervision-verde.py` los lunes a las 12:30 UTC, o a mano desde **Actions**. Solo se activa si defines la variable de repositorio `CHEMICALLAB_API_ORIGIN`. Registra si el servicio estaba dormido, el tiempo hasta la primera respuesta, cinco latencias en caliente y la estimación SCI vigente. Guarda el resultado como artefacto 90 días. No mantiene nada encendido: hace como máximo seis peticiones y termina.

En el panel de Render, **Metrics** muestra CPU y memoria del servicio, y en Neon, **Monitoring** muestra el uso de cómputo. Ninguno de los dos informa energía ni carbono.

## Datos que conviene traer después del despliegue

- URL del backend y del sitio estático.
- Tres arranques en frío medidos con `supervision-verde.py`, en días distintos, después de más de 15 minutos sin uso.
- Capturas o exportación de **Metrics** de Render (CPU y memoria) durante una clase real, y horas de cómputo de Neon de ese día.
- Si el servicio se reinició por memoria (evento *Out of memory* en **Events** de Render).
