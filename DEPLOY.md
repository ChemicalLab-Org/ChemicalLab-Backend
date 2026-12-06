# Guía de despliegue de ChemicalLab

El despliegue previsto para el piloto usa planes gratuitos:

| Pieza | Servicio | Región | Definición |
| --- | --- | --- | --- |
| Backend (Spring Boot, Docker) | Servicio web gratuito de Render | Ohio | [render.yaml](render.yaml) |
| PostgreSQL | Neon, plan gratuito | AWS US East (Ohio), `aws-us-east-2` | `tools/neon-inicializar.ps1` |
| Frontend (Angular) | Sitio estático gratuito de Render | Global | `render.yaml` y `DEPLOY.md` del repositorio frontend |

**La guía paso a paso está en [docs/despliegue-render-neon.md](docs/despliegue-render-neon.md).** Cubre el orden de arranque, las variables de entorno, la inicialización de la base, el arranque en frío y cómo despertar el servicio antes de clase.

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

## Desarrollo local

Sin variables, el perfil `dev` usa PostgreSQL local y el puerto 8080. Render inyecta `PORT` (10000 por omisión) y la aplicación lo lee con `server.port=${PORT:8080}`.

Esta guía no sustituye las copias de seguridad, la restauración ni una revisión de infraestructura antes de un uso que no sea el piloto.
