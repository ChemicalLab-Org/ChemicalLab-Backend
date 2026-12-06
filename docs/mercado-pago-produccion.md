# Mercado Pago en producción (suscripciones institucionales)

Este documento explica lo que **tú** debes hacer para activar los cobros reales del plan **ChemicalLab Institucional** (S/ 99 al mes, 200 usuarios y 2 GB). El modo real (`MERCADO_PAGO_LIVE`) viene **apagado** por defecto. Solo se activa con dos interruptores explícitos. Ningún token, clave ni dato de tarjeta se guarda en el repositorio. La tarjeta se ingresa únicamente en el checkout de Mercado Pago.

## 1. Crear la aplicación en Mercado Pago

1. Entra a [Mercado Pago Developers → Tus integraciones](https://www.mercadopago.com.pe/developers/panel/app) con la cuenta **vendedora** del negocio. Debe ser una cuenta de Perú.
2. Crea una aplicación con el producto **Suscripciones**. ChemicalLab crea suscripciones *sin plan asociado* y con pago pendiente; el pago se autoriza en el checkout hospedado (`init_point`). No crees planes en el panel.
3. En **Detalles de la aplicación**, anota el **ID de aplicación** (numérico).

## 2. Credenciales de prueba y de producción

- **Prueba** (Credenciales → Prueba). Se usa con `MERCADO_PAGO_TEST`. Necesitas un **vendedor de prueba** y un **comprador de prueba** de Perú, creados en **Cuentas de prueba**. Anota el *User ID* de cada uno y el correo del comprador. El vendedor de prueba debe tener la etiqueta `test_user` en `GET /users/me`.
- **Producción** (Credenciales → Producción). Se usa con `MERCADO_PAGO_LIVE`. Mercado Pago puede pedir que completes los datos del negocio para activarlas. El *User ID* del vendedor real es el ID de la cuenta vendedora. Al arrancar, el backend consulta `GET /users/me` y exige que el ID coincida, que el sitio sea `MPE` y que la cuenta **no** tenga la etiqueta `test_user`. Si no se cumple, el backend no arranca. Si Mercado Pago no responde, la comprobación se repite antes de cada alta o cancelación.

Guarda el Access Token y la clave de webhooks **solo** en las variables de entorno de Render. No los pegues en el chat, en Git, en tickets ni en el frontend.

## 3. Webhook

En la aplicación, abre **Webhooks → Configurar notificaciones** y registra:

- **URL modo producción**: `https://chemicallab-backend.onrender.com/api/subscriptions/v1/mercado-pago/webhook`.
- **URL modo pruebas**: la misma URL, si el backend de Render está en modo de pruebas, o la de tu backend aislado de pruebas.
- **Eventos**: **Planes y suscripciones** (`subscription_preapproval` y `subscription_authorized_payment`) y **Pagos** (`payment`).

Copia la **clave secreta** que genera Mercado Pago. Es el valor de `APP_SUBSCRIPTIONS_WEBHOOK_SECRET` y debe tener al menos 16 caracteres. El backend verifica la firma `x-signature` (HMAC-SHA256 con `id`, `x-request-id` y `ts`). En LIVE solo acepta notificaciones con `live_mode=true`. En pruebas solo acepta `live_mode=false`. Los dos modos nunca se mezclan.

## 4. Variables de entorno en Render (sin valores)

En el servicio del backend, abre **Environment**.

Para **producción** (`MERCADO_PAGO_LIVE`):

| Variable | Contenido |
|---|---|
| `APP_SUBSCRIPTIONS_ACCESS_ENABLED` | `true` |
| `APP_SUBSCRIPTIONS_MODE` | `MERCADO_PAGO_LIVE` |
| `APP_SUBSCRIPTIONS_LIVE_CONFIRMED` | `true` (segundo interruptor; sin él, el backend no arranca en LIVE) |
| `APP_SUBSCRIPTIONS_PAYMENTS_DISABLED` | `false` |
| `APP_SUBSCRIPTIONS_TOKEN` | Access Token de **producción** (secreto) |
| `APP_SUBSCRIPTIONS_WEBHOOK_SECRET` | Clave secreta de webhooks (secreto, 16+ caracteres) |
| `APP_SUBSCRIPTIONS_SELLER_ID` | User ID de la cuenta vendedora real |
| `APP_SUBSCRIPTIONS_APPLICATION_ID` | N.º de la aplicación **en producción** (ver la nota de abajo) |
| `APP_SUBSCRIPTIONS_RETURN_URL` | `https://<dominio-del-frontend>/suscripcion-institucional` (HTTPS obligatorio) |

En LIVE no se usan `APP_SUBSCRIPTIONS_BUYER_ID`, `APP_SUBSCRIPTIONS_BUYER_EMAIL` ni `APP_SUBSCRIPTIONS_LOCAL_API`. Mercado Pago exige `payer_email`. En LIVE se envía el correo de la cuenta del administrador que contrata, así que esa cuenta debe tener un correo válido. Ese administrador debe iniciar sesión en Mercado Pago con ese mismo correo para autorizar el pago.

> **`APP_SUBSCRIPTIONS_APPLICATION_ID` según el modo.** Mercado Pago devuelve en cada suscripción el campo `application_id` y el backend exige que sea **igual** al configurado.
> - En **pruebas** (`MERCADO_PAGO_TEST`) es el **«N.º de la aplicación» que muestra Credenciales de prueba** del vendedor de prueba. **No** es el de la aplicación real: con el de la aplicación real, la verificación falla (`condition=application_id`) y el pago queda como incierto aunque Mercado Pago haya creado la suscripción.
> - En **producción** (`MERCADO_PAGO_LIVE`) es el de la aplicación en producción (Detalles de la aplicación).
>
> Al cambiar de modo, cambia también `APP_SUBSCRIPTIONS_APPLICATION_ID` junto con el token y el `SELLER_ID`.

Para **pruebas** en Render (`MERCADO_PAGO_TEST`), usa el mismo conjunto con estos cambios: `APP_SUBSCRIPTIONS_MODE=MERCADO_PAGO_TEST`, `APP_SUBSCRIPTIONS_LIVE_CONFIRMED=false` (o sin definir), el Access Token y la clave de **prueba**, el *User ID* del vendedor de prueba, y además `APP_SUBSCRIPTIONS_BUYER_ID` y `APP_SUBSCRIPTIONS_BUYER_EMAIL` del comprador de prueba.

### Motivo de los fallos de verificación (registro en Render)

Si «Preparar pago» no muestra el enlace, el motivo queda en **Render → servicio del backend → Logs** (nivel `WARN`). Busca `Mercado Pago request failed` o `not verified`. Nunca se registran el token, el correo del pagador, los cuerpos de petición o respuesta ni la clave del webhook.

| Mensaje | Qué indica |
|---|---|
| `Mercado Pago request failed: method=… path=… http=… exception=… detail=…` | Falló la llamada. `path` no lleva identificadores ni query. `http=-` significa que no hubo respuesta (mira `exception`: `HttpTimeoutException`, `ConnectException`…). `detail` trae solo `error`, `message` y los `cause[].code` de Mercado Pago, acotados. |
| `Subscription checkout not verified: step=<paso> condition=<condición> ref=<contrato>` | La respuesta llegó pero no pasó la verificación. `step` es `verify_seller`, `create`, `read_subscription` u `observe`. |
| `Subscription not verified: step=observe condition=first_charge_date` | La fecha del primer cobro no coincide; el enlace no se expone. |
| `… reconciliation deferred: condition=… ref=…` | Lo mismo, durante los reintentos de conciliación. |

**Límite del campo `reason` (60 caracteres).** Mercado Pago rechaza con HTTP 400 (`message=reason has more than 60 characters`, seguido de `condition=http_status` en `step=create`) un `reason` de más de 60 caracteres. El backend envía `ChemicalLab <uuid-del-contrato>` (48 caracteres) y usa exactamente ese texto para crear y para buscar con `q`; el nombre del plan ya no forma parte del texto, así que renombrar el plan no puede volver a superar el límite.

Condiciones nombradas: `seller_id`, `seller_site`, `seller_test_user_tag`, `http_status`, `io_error`, `response_not_json_object`, `provider_id_format`, `id`, `provider_id`, `external_reference`, `collector_id`, `application_id`, `live_mode`, `status`, `payer`, `recurrence`, `currency`, `amount`, `preapproval_plan_id`, `free_trial`, `last_modified`, `checkout_link`, `first_charge_date`, `date_format_<campo>`. Las condiciones no cambian: solo se identifican. Los valores recibidos no se registran; compáralos con la consola de Mercado Pago.

## 5. Base de datos

Antes de desplegar este backend, **detén el servicio**, respalda PostgreSQL y aplica una sola vez `src/main/resources/db/runtime/subscriptions-v3.sql` (después de v1 y v2). Es aditivo y transaccional. Con las suscripciones habilitadas, el backend no arranca sin esa ampliación.

```powershell
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/runtime/subscriptions-v3.sql
```

## 6. Checklist antes de salir a producción

1. Completa el flujo en `MERCADO_PAGO_TEST` con el vendedor y el comprador de prueba y una tarjeta de prueba de Perú:
   - **Preparar pago durante la prueba.** Comportamiento **observado en el sandbox** (diciembre de 2026; la documentación oficial no lo detalla y **en LIVE no está verificado**): al pedir `start_date` futura, Mercado Pago devuelve la misma `start_date` pero modela el primer cobro como `auto_recurring.free_trial` de N **días enteros contados desde la creación** (`{"frequency":31,"frequency_type":"days","first_invoice_offset":31}`) y fija `next_payment_date` = creación + N días, con N redondeado hacia arriba. El cobro cae entre 0 y 24 h **después** de lo pedido y puede estar en otro día calendario de Lima. ChemicalLab acepta ese `free_trial` solo si el contrato tiene fecha de primer cobro, es un objeto con `frequency` entera mayor que 0 y `frequency_type` `days` o `months`, y `preapproval_plan_id` es nulo o ausente; en contratos sin primer cobro diferido cualquier `free_trial` sigue rechazado (`condition=free_trial`). La suscripción autorizada solo se acepta si `next_payment_date` es **no anterior** a la fecha pedida (truncada al segundo) y **no posterior a 24 h y 5 min** de ella; si no, no se muestra el checkout y se cancela la autorización. Mercado Pago puede hacer un **cargo mínimo de validación de la tarjeta que luego reembolsa**. Antes de LIVE, repite esta comprobación con una suscripción real de prueba en producción.
   - El cobro del día del fin de la prueba se aprueba y aparece en **Facturas y pagos** con monto, estado y la marca y los últimos 4 dígitos. Si Mercado Pago no devuelve `card.last_four_digits`, se muestra solo la marca.
   - Un **rechazo** aparece como *Pago fallido* con su categoría. Luego revisa los reintentos de Mercado Pago: según su documentación, hasta 4 en 10 días, y la baja automática tras 3 cuotas rechazadas.
   - **Cambiar método de pago**: la suscripción anterior se cancela solo después de que la nueva queda autorizada. El próximo cobro ocurre una sola vez.
   - **Cancelar renovación**: se conserva el período pagado y no hay más cobros.
2. Confirma que los webhooks de prueba llegan firmados y que el panel muestra los estados correctos.
3. Revisa con Mercado Pago que la cuenta vendedora de producción esté habilitada para **Suscripciones en Perú (PEN)**.
4. Respalda la base y aplica `subscriptions-v3.sql` (sección 5).
5. Carga las variables de producción (sección 4) y despliega. En los logs no debe aparecer `The configured seller is not a live Mercado Pago Peru account`.
6. Haz una contratación real controlada con un colegio propio. Verifica el estado y la factura, y cancela la renovación si no debe continuar. Los reembolsos y los comprobantes electrónicos (SUNAT) se gestionan fuera de ChemicalLab y no son parte de esta versión.

## 7. Volver a modo pruebas o pausar los cobros

- **Pausar los cobros sin perder lo pagado (recomendado).** Mantén `APP_SUBSCRIPTIONS_MODE=MERCADO_PAGO_LIVE` y `APP_SUBSCRIPTIONS_LIVE_CONFIRMED=true`, y pon `APP_SUBSCRIPTIONS_PAYMENTS_DISABLED=true`. Se dejan de crear y conciliar suscripciones, pero los períodos ya pagados en LIVE siguen dando acceso.
- **Volver a pruebas.** Cambia a `APP_SUBSCRIPTIONS_MODE=MERCADO_PAGO_TEST` con `APP_SUBSCRIPTIONS_LIVE_CONFIRMED=false` y las credenciales de prueba (sección 4). Cada modo solo ve sus propios contratos y facturas, así que los pagos reales dejan de contar mientras estés en pruebas. Hazlo solo si no hay colegios con pagos reales vigentes. Las suscripciones reales siguen activas en Mercado Pago: cancélalas desde el panel de cada colegio **antes** de cambiar de modo.
- **Apagar todo.** `APP_SUBSCRIPTIONS_MODE=DISABLED` (sin cobros). Con `APP_SUBSCRIPTIONS_ACCESS_ENABLED=true`, se mantienen la prueba y las cortesías.

## Lo que se confirmó en la documentación de Mercado Pago (diciembre de 2026)

Ver la descripción del PR del backend: qué está documentado y qué no (fecha de inicio diferida, datos enmascarados de la tarjeta, cambio de tarjeta y reintentos).
