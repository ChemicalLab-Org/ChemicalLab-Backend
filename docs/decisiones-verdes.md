# Decisiones de arquitectura y código que reducen trabajo

Registro del 5 de diciembre de 2026, criterio 9 de la matriz de software verde. Cada decisión indica la evidencia y su tipo. **Medido** significa medido en esta sesión o en una campaña anterior con SHA identificado. **No medido** significa que la decisión se apoya en documentación del proveedor o en razonamiento, y queda pendiente de verificar en el hosting. Las cifras y los métodos están en [la medición de diciembre](software-verde-medicion-2026-12.md).

## Decisiones vigentes

| Decisión | Trabajo que evita | Evidencia | Tipo |
| --- | --- | --- | --- |
| Lectura de la ficha de pizarra con proyección acotada, sin hidratar perfiles ni el bytea de la captura (PR #89 del backend) | Consultas y CPU por respuesta | Campaña alternada con configuración controlada y respuestas idénticas: SQL por respuesta 41,1 → 19,1 (−53 %), CPU Java 22,4 → 14,3 ms (−36 %), CPU PostgreSQL 12,0 → 6,05 ms (−49 %), mediana 23,6 → 12,7 ms | Medido (energía no concluyente, ver criterio 12) |
| Pizarra por STOMP con difusión desde el servidor, sin sondeo periódico del cliente | Peticiones repetidas mientras no hay cambios | Backend sin clientes: 0,0016 núcleos. Con 31 sockets abiertos y sin carga: 0,099 núcleos. La carga sostenida de 30 alumnos consumió 0,144 núcleos Java. | Medido |
| Ventana de clase en lugar de servicio siempre encendido: el servicio gratuito duerme tras 15 min sin tráfico | Horas de cómputo fuera de clase | Un arranque en frío cuesta ≈43–47 s de CPU con la JVM por omisión y 25,4 s con la configuración de `render.yaml`. El reposo vacío cuesta 0,0016 núcleos, así que **solo en tiempo de CPU del proceso** un arranque equivale a entre 4,4 y 7,5 h de reposo. La energía de la plataforma de Render durante el reposo no se publica. | Medido (proceso); plataforma no medida |
| Despertar en un solo GET a `/api/health` al abrir la página de inicio de sesión (`ServerWakeService` del frontend), sin pings periódicos | Mantener el servicio despierto artificialmente | Una petición por carga de la página de acceso, sin cabecera de autorización, desactivada en los demás entornos (3 pruebas unitarias). | Verificado por pruebas |
| Pool de Hikari configurable en producción (`DB_POOL_MAX`, `DB_POOL_MIN_IDLE=0`, `DB_POOL_IDLE_TIMEOUT_MS`) | Conexiones ociosas permanentes contra Neon | Docker 512 MB: la clase de 30 alumnos completó sin errores con un pool de 5 ([criterio 28](software-verde-medicion-2026-12.md#criterio-28-backend-en-512-mb)). Que Neon escale a cero con conexiones abiertas no está documentado por Neon. | Medido (pool); escala a cero no medida |
| Swagger y OpenAPI desactivables en producción (`API_DOCS_ENABLED=false`) | Clases y memoria cargadas sin uso escolar | Incluido en la variante «ligero» medida en el contenedor | Medido en conjunto, no aislado |
| JVM ajustada al contenedor y solo compilador C1 (`JAVA_TOOL_OPTIONS` del [render.yaml](../render.yaml)) | CPU de compilación JIT en un servicio de vida corta | Docker 512 MB / 1 CPU: CPU hasta estar listo 42,1 → 25,4 s (−40 %), CPU de la clase 55,8 → 31,7 s (−43 %), pico de memoria 426 MiB | Medido |
| Contratos SQL aplicados una vez con registro SHA-256 (`tools/neon-aplicar-sql.ps1`) y `ddl-auto=validate` en Render | Regenerar o comparar el esquema en cada arranque | Arranque con `validate` medido en el contenedor | Medido en conjunto |
| Frontend como sitio estático con `Cache-Control: immutable` para JS y CSS con hash | Transferencias repetidas entre clases | Carga inicial: 808 kB sin comprimir, ≈185 kB de transferencia estimada por Angular; rutas de administración y tabla periódica diferidas | Tamaño medido; caché no medida en el navegador del colegio |
| Supervisión periódica sin procesos permanentes (`tools/supervision-verde.py`, workflow semanal) | Un agente de monitoreo encendido 24/7 | Como máximo 1 + 5 peticiones a `/api/health` por ejecución | Verificado en local |

## Optimizaciones identificadas y no aplicadas

Las encontró el perfilado del criterio 23. No se aplicaron porque afectan seguridad o consistencia y requieren su propia revisión y pruebas.

1. **Verificación de contraseña doble.** `CompatiblePasswordEncoder` verifica Argon2id y BCrypt en tiempo constante en cada inicio de sesión. Durante la preparación de la clase BCrypt ocupó ≈26 % de las muestras de CPU y Argon2 ≈18 %. En una instalación nueva sin hashes BCrypt heredados se podría retirar la rama BCrypt, después de comprobar que no queda ninguno.
2. **Bloqueo de la evaluación al guardar respuestas.** `select id from evaluation_runtime.resources … for update` fue la consulta con más tiempo total (332 llamadas, 1,74 s). Serializa los guardados de 30 alumnos sobre una misma fila. Se evaluaría `for share` si el contrato de cierre lo permite.
3. **Revalidación por destinatario en la difusión de la pizarra.** Cada trazo revalida sesión y derechos de cada receptor: 7703 ejecuciones de la consulta de derechos y 16 083 `BEGIN READ ONLY` en 2 minutos de carga. Una revalidación por lotes o con caché de vida corta reduciría consultas, siempre que se mantenga la revocación inmediata.

4. **Errores de plazo sin registrar.** Con CPU escasa, el plazo de la transacción de inicio de sesión vence como `org.hibernate.TransactionException`. El manejador global lo responde como 500 genérico (no como 503 `QUERY_TIMEOUT`) y no lo registra. Mapearlo y registrarlo facilitaría diagnosticar el despliegue.

## Decisiones descartadas

- **Imagen nativa (GraalVM) o reescritura.** El arranque en frío es el costo más visible, pero el ajuste de la JVM (C1) ya lo reduce un 40 % medido. Una imagen nativa exigiría revisar reflexión, proxies de Spring y la batería completa de pruebas.
- **Mantener el servicio despierto con un cron externo.** Consume horas gratuitas y cómputo fuera de clase. El despertar se hace bajo demanda (inicio de sesión o `supervision-verde.py --solo-despertar` antes de la clase).
