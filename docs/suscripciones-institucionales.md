# Suscripciones institucionales de ChemicalLab

El acceso comercial y los cobros quedan deshabilitados por defecto. Para activar la prueba inicial, las cortesías y sus límites sin proveedor, usa `APP_SUBSCRIPTIONS_ACCESS_ENABLED=true` con `APP_SUBSCRIPTIONS_MODE=DISABLED`. Las modalidades de cobros de prueba son `LOCAL_TEST` y `MERCADO_PAGO_TEST`. El perfil `prod` rechaza el uso del adaptador en ambas modalidades. Si suspendes el adaptador en un entorno de prueba que ya tiene facturas, conserva su modo y establece `APP_SUBSCRIPTIONS_PAYMENTS_DISABLED=true` para seguir consultando los períodos registrados bajo ese modo. El navegador muestra el entorno de prueba y abre un checkout hospedado. La URL de retorno lleva de vuelta al panel del colegio en la misma pestaña. El panel consulta el estado al servidor.

## Alta, plan y consumo

1. Instala `src/main/resources/db/runtime/subscriptions-v1.sql` y luego `subscriptions-v2.sql` después de los contratos de evaluación, contenidos, pizarras, administración y acuerdos. La ampliación es transaccional y la instalación por sí sola deja las instituciones existentes fuera del módulo comercial. La API comprueba la versión de la ampliación cuando se habilita el acceso comercial.
2. El operador con facultad de plataforma verifica el colegio mediante `POST /api/platform/institutions/{id}/subscription/v1/verify` con `evidenceReference`. Usa una referencia interna estable de la misma entidad verificada, reutilizada al detectar una solicitud repetida. La referencia debe ser opaca y única. Una institución verificada empieza su prueba al encontrarse habilitada administrativamente, o al habilitarse por primera vez después de la verificación. Si la institución ya estaba habilitada al verificarla, el reloj empieza en la verificación.
3. El operador registra evidencia de la facultad comercial mediante `POST /api/platform/institutions/{id}/subscription/v1/authority` con `accountId`, `evidenceReference` y `validUntil` en ISO-8601. Solo puede designar a otra cuenta vinculada al colegio. Un `validUntil` explícitamente nulo revoca. La representación comercial exige membresía vigente y cuenta habilitada. Los administradores institucionales vigentes tienen lectura comercial. Los roles, por sí solos, carecen de facultad para contratar o cancelar. Los acuerdos vigentes, cuando estén habilitados, también se comprueban al contratar.
4. En Angular abre Administración institucional y elige Suscripción. Las gestiones siguen disponibles desde Mis acuerdos y privacidad.

El plan inicial tiene un precio mensual de PEN 99.00, 200 plazas activas y 2 GB decimales (2 000 000 000 bytes). Incluye las funcionalidades académicas y carece de cargo de instalación. La versión queda fijada al verificar el colegio y se referencia también en cada autorización. La tabla de versiones es de solo inserción.

Una plaza activa corresponde a una cuenta única con membresía marcada activa en la institución. La plaza se reserva desde el alta activa hasta que la membresía se marca inactiva. La intervención de un operador que desactiva globalmente una cuenta, el fin de una matrícula, la fecha de vigencia de un rol y la duplicación de roles no modifican el contador. Una cuenta compartida ocupa una plaza por colegio. El contador y la mutación de membresía se confirman en la misma transacción. Al incorporar un colegio se exige que su uso existente quepa en el plan.

El almacenamiento se obtiene de `evaluation_runtime.quotas.used_bytes`. Mide las representaciones lógicas registradas por los disparadores de los contratos institucionales de evaluación, contenidos y pizarras. Incluye revisiones, entregas, intentos y operaciones medidos por evaluación, archivos binarios medidos por contenido y estados, capturas y registros de pizarra medidos por pizarra. El presupuesto técnico previo de filas sigue vigente. La cifra excluye el espacio físico de PostgreSQL, WAL, índices, relaciones no medidas, backups y registros comerciales. Los disparadores existentes conservan el control transaccional de almacenamiento. La gestión comercial usa sus propias tablas.

## Alta y catálogo local

Sobre los contratos de evaluación, contenidos y pizarras ya instalados, aplica en orden administración v1 y v2, acuerdos v1 y v2 y suscripciones v1 y v2. En una base existente aplica únicamente las ampliaciones correspondientes que todavía falten. Ejecuta cada archivo por separado con los escritores detenidos y `psql -X -v ON_ERROR_STOP=1`.

Con `PGHOST`, `PGPORT`, `PGDATABASE` y las credenciales locales de PostgreSQL configurados, ejecuta `python tools/publish-local-agreements.py <directorio-privado> <psql>`. El directorio contiene `terminos-de-uso.md`, `aviso-de-privacidad.md`, `informacion-y-autorizaciones-familiares.md` y `condiciones-institucionales.md`. Cada archivo comienza con un encabezado de título y contiene el texto completo. El publicador valida los textos, conserva huellas y versiones y exige avanzar el número para cambiar una versión publicada. `--terms-renewal` indica si los términos personales requieren una nueva aceptación. El texto institucional se conserva como modelo privado y se vincula a cada colegio al crearlo. La plantilla local no sustituye la revisión de condiciones operativas y del tratamiento de datos antes de producción.

El alta de docentes y de estudiantes desde los paneles registra el rol y las pertenencias en la misma transacción. El alta ejecutada por el docente requiere docencia vigente en la clase e incluye automáticamente la matrícula. Los recibos permiten repetir la operación desde el formulario sin guardar la contraseña temporal en la tabla de recibos.

## Cortesías

La autoridad de plataforma puede conceder, ampliar o retirar el acceso desde la ficha de un colegio verificado. Cada operación conserva su actor, fechas, motivo y recibo. Si se omite el vencimiento de una nueva concesión, se calcula un mes calendario en America/Lima. La vigencia es la unión de prueba, cortesías activas y pagos válidos de ese entorno. Suspender el colegio conserva el historial. Retirar una cortesía mantiene todo período pagado que siga vigente.

## Prueba, autorización y vigencia

- El mes de prueba se calcula en America/Lima hasta la misma hora del mes siguiente. Si el día falta, vence el último día de ese mes. El límite superior se excluye. La verificación y la prueba son permanentes. Suspender el colegio, revocar facultades o cancelar y volver a contratar conserva esas fechas.
- El checkout se abre al terminar la prueba. Se solicita una suscripción pendiente con frecuencia mensual y sin una segunda prueba. El alta remota exige confirmación del representante y una reserva de creación persistente. El POST de preapproval carece de una garantía documentada de idempotencia en su referencia. Tras éxito, timeout, desconexión o estado ambiguo se reconcilia con la referencia exacta. Si la búsqueda devuelve cero coincidencias o más de una, se retiene la reserva y se sigue investigando con retroceso. No se repite el POST. Esta versión no permite liberar una reserva ambigua desde el panel.
- El webhook auténtico despierta una revisión. La HMAC usa el manifiesto del proveedor con `data.id` en minúsculas, `x-request-id` y `ts`. La entrega válida se registra una vez por tópico, recurso y solicitud. Las lecturas canónicas relacionan la suscripción, factura y pago con la referencia de ChemicalLab, aplicación, vendedor, importe, moneda y comprador de prueba. Se exige `live_mode=false` en el pago. Solo el pago aprobado produce vigencia para su ciclo. El ciclo se ancla en la fecha de débito auténtica y usa un mes calendario en Lima. Un pago anticipado espera el inicio de su ciclo y un pago tardío da acceso hasta el vencimiento de ese ciclo.
- El rechazo o la espera no conceden vigencia. Los reembolsos totales o parciales y los contracargos invalidan la factura afectada. Otra factura aprobada conserva su propia vigencia. La cancelación confirmada detiene la renovación y conserva la vigencia ya pagada. Un período pagado futuro o vigente impide emitir otra alta. Una observación anterior no deshace la cancelación o reversión ya registrada.
- Al vencer la prueba o el período pagado, se impiden nuevas operaciones institucionales activas, el acceso a la pizarra en vivo y el inicio de intentos. Un intento abierto puede leer, guardar y enviar dentro de sus reglas académicas originales, sujeto a sus permisos y plazos existentes. Las lecturas históricas y operaciones de cierre siguen sus permisos anteriores. Los estados administrativo, comercial y de acuerdos se comprueban de manera independiente. El módulo conserva datos y no programa borrados.
- Las lecturas usan PostgreSQL y realizan cero llamadas al proveedor. Se encolan notificaciones, con reintentos acotados por entrega y retroceso. La reconciliación de contingencia toma hasta seis contratos vencidos por pasada y la primera página de hasta 20 facturas por contrato consultado. Las entregas específicas cubren facturas fuera de esa ventana. Las suscripciones canceladas se revisan durante 35 días como respaldo para eventos de reversión. Los casos ambiguos vuelven a consultar con retroceso hasta 12 horas. La conciliación histórica masiva y la atención de reservas bloqueadas requieren un procedimiento operativo antes de habilitar el producto.

## Verificación reproducible

En PowerShell 7, con Java 17, PostgreSQL 18 y Node 24, genera el JAR con `./mvnw.cmd -DskipTests package`. En una consola inicia el entorno existente en un directorio nuevo y puertos locales libres.

```powershell
./tools/run-runtime-journey.ps1 -PostgresBin "<bin>" -Java "<java.exe>" -Jar "target/chemical-lab-backend-0.0.1-SNAPSHOT.jar" -RunDirectory "<directorio-nuevo>" -Administration -Subscriptions -DatabasePort 55542 -HttpPort 18093 -SubscriptionMockPort 18094
```

Cuando la primera consola indique que está lista, ejecuta el verificador en otra. El doble registra cada intento vencido, factura y llamada. El verificador usa HTTP real, la base desechable y restauración lógica en una segunda base. El archivo `subscription-results.json` contiene las etapas y contadores.

```powershell
node tools/verify-subscriptions-runtime.mjs "<directorio-nuevo>" "<bin>/psql.exe" 55542 18094
```

En frontend, ejecuta `npm ci`, `npm run build` y `npm test -- --watch=false`. El test del panel comprueba presentación de importes del servidor, cambio de institución y los cuerpos de contratación y cancelación.

## Preparación de Mercado Pago Perú

1. Desde **Tus integraciones** en Mercado Pago Developers, selecciona una aplicación dedicada a **Suscripciones** para Perú. En **Credenciales**, elige el entorno **Prueba**. Obtén el Access Token de prueba, el identificador de aplicación y el del vendedor de prueba. Usa un comprador de prueba distinto, del mismo país, e identifica su cuenta y correo de prueba. Confirma con Mercado Pago que devuelve una identidad peruana de prueba con la API `GET /users/me`. El modo exige un vendedor con etiqueta `test_user` y sitio `MPE` antes de crear o cancelar. Si la aplicación o el producto no soportan esa combinación, conserva el modo local hasta confirmarlo con Mercado Pago.
2. Inyecta en el proceso local del backend, mediante tu gestor de secretos o variables de sesión, `APP_SUBSCRIPTIONS_MODE=MERCADO_PAGO_TEST`, `APP_SUBSCRIPTIONS_TOKEN`, `APP_SUBSCRIPTIONS_WEBHOOK_SECRET`, `APP_SUBSCRIPTIONS_SELLER_ID`, `APP_SUBSCRIPTIONS_APPLICATION_ID`, `APP_SUBSCRIPTIONS_BUYER_ID`, `APP_SUBSCRIPTIONS_BUYER_EMAIL` y `APP_SUBSCRIPTIONS_RETURN_URL`. Guarda el Access Token y la clave de firma exclusivamente en el backend. Evita pegarlos en el chat, argumentos de procesos, trazas, Git o Angular. Usa únicamente medios de pago ficticios en la sesión del comprador de prueba.
3. La entrega real necesita una URL HTTPS accesible por Mercado Pago para `/api/subscriptions/v1/mercado-pago/webhook` y autorización para que el destino exista. En el panel de Webhooks de prueba selecciona **Planes y suscripciones** y **Pagos**. Verifica la firma real de ambos tópicos de suscripción y el tópico de pago. El módulo espera el checkout de Perú, la identidad de prueba, los campos estructurales y la relación de factura y pago descritos arriba. Confirma ese contrato con respuestas del vendedor de prueba antes de dar la integración por validada.
4. En la prueba externa, confirma la URL de checkout emitida, las fechas de débito, la respuesta de cancelación, los reintentos y los eventos de devolución o disputa. Registra el resultado con IDs anonimizados. El módulo queda en pruebas hasta contar con validación externa, condiciones comerciales definitivas y el procedimiento operativo acordado.

Fuentes oficiales de Mercado Pago Perú. [Suscripción con pago pendiente](https://www.mercadopago.com.pe/developers/es/docs/subscriptions/integration-configuration/subscription-no-associated-plan/pending-payments) · [Crear suscripción](https://www.mercadopago.com.pe/developers/es/reference/online-payments/subscriptions/create-preapproval/post) · [Gestión y cancelación](https://www.mercadopago.com.pe/developers/es/docs/subscriptions/subscription-management) · [Factura recurrente](https://www.mercadopago.com.pe/developers/es/reference/online-payments/subscriptions/get-authorized-payment/get) · [Webhooks y firma](https://www.mercadopago.com.pe/developers/es/docs/links-and-debts/additional-content/your-integrations/notifications/webhooks) · [Credenciales de prueba](https://www.mercadopago.com.pe/developers/es/docs/subscriptions/additional-content/your-integrations/credentials).

[Revisión de integración y escenarios de vencimiento y Edge](revision-suscripciones.md).

## Administración coordinada de colegios

Con el backend detenido, respalda PostgreSQL en formato personalizado y verifica el catálogo de restauración. Aplica `administration-v3.sql` después de `administration-v2.sql`, `agreements-v2.sql` y `subscriptions-v2.sql`. El archivo es transaccional y se aplica una sola vez. El entorno de pruebas puede usar una copia descartable del esquema.

Aplica `administration-v4.sql` después de `administration-v3.sql` para habilitar el soporte de usuarios desde la plataforma. La migración agrega el historial de operaciones de soporte sin modificar las cuentas, las pertenencias ni los registros históricos existentes.

El alta conjunta utiliza una sola transacción para colegio, cuota, contrato disponible, cuenta, pertenencia, principal, revisión y respaldo opcional. Los recibos de emisión se limitan al operador que inició la operación y comprueban que la contraseña temporal siga vigente. Su reproducción depende de la clave de la instalación. El respaldo de PostgreSQL incluye los PDFs privados y sus relaciones. Mantén los respaldos y los textos legales locales en almacenamiento privado.

Designa explícitamente al principal de los colegios existentes y verifica su representación desde la ficha. La designación por sí sola no crea una aceptación. Una revisión favorable sin vencimiento se mantiene hasta revocación por sustitución. Una fecha real, cuando corresponde, limita ambas facultades. Las decisiones históricas, el comienzo de la prueba y sus límites permanecen en sus registros originales.

Aplica `administration-v5.sql` después de v4 en instalaciones coordinadas. Las vistas de representación requieren un principal designado incluso en colegios históricos. Se conservan las cuentas, los otorgamientos y las decisiones existentes. Para recuperar la gestión contractual de un colegio sin principal, la plataforma debe designarlo y verificar su representación.

El administrador institucional opera usuarios, períodos, secciones, matrículas, asignaciones y biblioteca de su colegio. Plataforma puede crear un administrador adicional desde Usuarios indicando la solicitud del colegio en el motivo. El alta conserva al principal actual. Los gestores históricos mantienen gestión de usuarios ordinarios y los coordinadores históricos mantienen gestión académica. Ambas funciones tienen acceso al resumen de su colegio. Las altas nuevas ofrecen docente y alumno al colegio y también administrador institucional a plataforma.

### Configuración en Mercado Pago Perú para el ensayo externo

1. En **Tus integraciones**, abre una aplicación peruana para **Suscripciones**. ChemicalLab crea una suscripción mediante la API con pago pendiente, sin crear un plan en el panel. En **Detalles de la aplicación**, copia el ID numérico de aplicación. En **Credenciales → Prueba**, localiza el Access Token de prueba y el User ID de la cuenta de prueba que corresponda al vendedor. Antes de contratar, comprueba en el backend que el token corresponde a ese ID y que GET /users/me devuelve MPE y la etiqueta test_user. Si esa combinación falla, conserva este entorno con los cobros deshabilitados hasta aclararlo con Mercado Pago.
2. En **Cuentas de prueba**, reutiliza un comprador peruano distinto del vendedor si ya existe. El checkout actual verifica un comprador de prueba concreto y requiere su ID y su correo de prueba. Si falta ese perfil, crea únicamente el comprador. Usa sus datos de acceso, código de verificación si se solicita y una tarjeta de prueba peruana en el checkout hospedado.
3. Prepara una instancia aislada con datos ficticios, perfil dev, almacenamiento separado y una URL privada de retorno al panel /suscripcion-institucional que el navegador de prueba pueda abrir. Para las notificaciones, prepara un dominio con TLS válido y un proxy que enrute únicamente POST /api/subscriptions/v1/mercado-pago/webhook hacia ese backend. Conserva la consulta data.id, el cuerpo y los encabezados x-signature y x-request-id. Mantén el resto de la API, el frontend administrativo, 4207 y PostgreSQL fuera de la publicación.
4. En **Webhooks → Configurar notificaciones → URL modo pruebas**, registra el destino HTTPS aprobado. Marca **Planes y suscripciones** y **Pagos**, guarda y copia la clave secreta generada. Prueba primero la entrega desde el simulador del panel y luego sigue un checkout de prueba hasta una factura con pago aprobado. Contrasta el importe, la moneda, la identidad y la vigencia en ChemicalLab con los registros del proveedor.

Introduce los valores en el proceso del backend aislado. En PowerShell 7 puedes pegar los dos secretos en prompts enmascarados de la misma sesión que lanzará el backend. Así quedan fuera del historial de comandos y de los argumentos de Java.

```powershell
$env:APP_SUBSCRIPTIONS_MODE = 'MERCADO_PAGO_TEST'
$env:APP_SUBSCRIPTIONS_ACCESS_ENABLED = 'true'
$env:APP_SUBSCRIPTIONS_PAYMENTS_DISABLED = 'false'
$env:APP_SUBSCRIPTIONS_APPLICATION_ID = Read-Host 'ID de aplicación'
$env:APP_SUBSCRIPTIONS_SELLER_ID = Read-Host 'User ID del vendedor de prueba'
$env:APP_SUBSCRIPTIONS_BUYER_ID = Read-Host 'User ID del comprador de prueba'
$env:APP_SUBSCRIPTIONS_BUYER_EMAIL = Read-Host 'Correo del comprador de prueba'
$env:APP_SUBSCRIPTIONS_RETURN_URL = Read-Host 'URL de retorno al panel de prueba'
$env:APP_SUBSCRIPTIONS_TOKEN = Read-Host 'Access Token de prueba' -MaskInput
$env:APP_SUBSCRIPTIONS_WEBHOOK_SECRET = Read-Host 'Clave de firma Webhooks' -MaskInput
# Inicia el backend de prueba desde esta sesión, con su propia base de datos.
```

Documentación de Mercado Pago Perú. [Credenciales](https://www.mercadopago.com.pe/developers/es/docs/subscriptions/additional-content/your-integrations/credentials) · [Cuentas de prueba](https://www.mercadopago.com.pe/developers/es/docs/subscriptions/additional-content/your-integrations/test/accounts) · [Compra de prueba](https://www.mercadopago.com.pe/developers/es/docs/subscriptions/integration-test/payment-approval) · [Webhooks](https://www.mercadopago.com.pe/developers/es/docs/subscriptions/additional-content/your-integrations/notifications/webhooks).
