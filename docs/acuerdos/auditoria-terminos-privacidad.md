# Auditoría de términos, privacidad y acuerdos (Tarea 3a)

**Estado: auditoría de solo lectura. Este documento no cambia ningún comportamiento ni texto del backend.** Las decisiones de producto de la sección 10 fueron respondidas el 6 de diciembre de 2026 (ver «Decisiones confirmadas»). Lo marcado como «requiere revisión legal» sigue pendiente.

Fecha de la revisión: 6 de diciembre de 2026. Base: backend `develop` en `df4d1e0` y frontend `develop` en `9dbd922`.

**Método y límites.** Es una revisión de código, esquema SQL y documentos del repositorio. No abrí el servicio desplegado ni vi el catálogo realmente publicado: los textos aprobados no se versionan en el repositorio (`tools/neon-inicializar.ps1 -DocumentosAcuerdos`), así que **no puedo afirmar qué texto lee hoy un usuario**. No soy asesor jurídico: lo que depende de la ley figura como **requiere revisión legal**.

## 1. Documentos que existen

| Documento | Tipo (`kind`) | Autoridad | ¿Obligatorio? | Dónde se publica |
| --- | --- | --- | --- | --- |
| Términos de uso | `TERMS` | `SELF` (la propia cuenta) | Sí, global | `/terminos`, `/acuerdos` (público) |
| Aviso de privacidad | `NOTICE` | `SELF` | No (constancia voluntaria) | `/privacidad`, `/acuerdos` (público) |
| Información y autorizaciones familiares | `NOTICE` | `SELF` | No | `/acuerdos` (público) |
| Condiciones institucionales | `INSTITUTIONAL` | `INSTITUTION` (director verificado) | Sí, por colegio | Se instala por colegio (`installInstitutionalContract`), no es público |
| Consentimiento por finalidad | `CONSENT` | `VERIFIED` (representante o adolescente revisado) | No | **Ninguno publicado** (la finalidad no se ha aprobado) |

Fuentes: `agreements-v1.sql` (restricciones de `series`), `publish-local-agreements.py`, `AgreementService`. Las copias de `docs/acuerdos/*.md` son borradores con `{{TITULAR}}`, `{{DOMICILIO}}`, `{{CONTACTO}}` y secciones «Pendientes de publicación»; el script de publicación las rechaza mientras tengan marcadores.

## 2. Quién acepta qué, cuándo y dónde se registra

- **Términos de uso**: toda cuenta, de cualquier rol (también alumnos), los acepta por sí misma con una casilla única («He leído y acepto…») en `/auth/completar-acceso`, justo después de cambiar la contraseña temporal o en el primer acceso si ya no es temporal. No existe «rechazar»: quien no acepta no avanza.
- **Aviso de privacidad y aviso familiar**: se muestra un enlace en esa pantalla; **no** se pide ni se ofrece constancia desde la interfaz (ver H2).
- **Condiciones institucionales**: solo el director cuya facultad verificó ChemicalLab las acepta, desde su cuenta individual, con su propia casilla («Acepto en representación del colegio…»).
- **Registro**: `agreement_runtime.decisions`, tabla de solo inserción (disparadores `reject_mutation`). Guarda versión, huella SHA-256 del texto (calculada por la base), actor, destinatario (`subject_id`, nulo si es institucional), acción, `request_id` idempotente y fecha del servidor. No guarda IP, dispositivo ni edad, y coincide con lo que dice el aviso.
- **Consulta**: la persona ve su historial en `/mi-cuenta/autorizaciones`; el director ve el del colegio.

## 3. Qué pasa al cambiar de versión

- Una versión nueva con el **mismo `renewal`** (corrección editorial) no pide nada: el sistema muestra el nuevo texto y su resumen de cambios, y las decisiones anteriores siguen vinculadas a la versión y huella que se firmaron.
- Si el operador sube el `renewal` (cambio de obligaciones), `pendingScope` devuelve pendiente y **cada petición `/api/**` se rechaza con 403 `AGREEMENTS_REQUIRED`** hasta aceptar de nuevo; el guard del frontend lleva a `/auth/completar-acceso`. Afecta también a sesiones abiertas, en la siguiente petición.
- `NOTICE` obliga a `renewal = 1`: un aviso nuevo nunca bloquea; permite otra constancia por versión.
- No hay aviso proactivo (correo ni mensaje) de que cambió un documento: la persona se entera al ser bloqueada. El producto no tiene canal de correo.

## 4. ¿Se bloquea el acceso hasta aceptar?

Sí, de forma real y en el servidor: `JwtAuthenticationFilter` consulta la base en cada petición (salvo recuperación de sesión, acuerdos, historial publicado y gestión de suscripción). Con términos pendientes todo lo demás responde 403. Con condiciones institucionales pendientes se bloquea el ámbito de ese colegio; el director conserva `school-status` para poder aceptar.

Efecto secundario relevante para la Tarea 1: esa comprobación es **una consulta SQL adicional por petición** (dos si la ruta contiene `/classes/`). En 0,1 CPU y con Neon es coste real; no lo cambié.

## 5. Menores y aviso a familias

- Los colegios van de 1.º a 5.º de secundaria; es decir, hay menores de 18 años y probablemente menores de 14.
- Los alumnos aceptan los términos **ellos mismos** (autoridad `SELF`). `agreements-v1.sql` y la guía dicen que `SELF` debe reservarse a supuestos con capacidad confirmada, pero `publish-local-agreements.py` publica `TERMS` con `SELF` para todos. **Requiere revisión legal**: validez de esa aceptación por tramos de edad y quién debe actuar.
- El aviso familiar y la autorización por finalidad **no se presentan a las familias dentro del producto**: el colegio informa y conserva la evidencia fuera de la plataforma; ChemicalLab solo guarda un caso por alumno (`family_cases`: `PENDING`, `VERIFIED`, `DENIED`, `WITHDRAWN`, `NOT_REQUIRED`, con base `PARENT_OR_GUARDIAN` o `CAPABLE_ADOLESCENT`, vigencia y código de expediente).
- **Sin caso registrado no hay bloqueo** (`academicHold` solo actúa si existe un caso distinto de `NOT_REQUIRED` y no verificado o vencido). El aviso afirma que «cuando una autorización sea necesaria para participar y falte o se retire, se limita esa participación»; eso solo se cumple si el colegio registró el caso. No existe un estado «sin revisar» por defecto (ver H4).
- Los alumnos creados por un docente en el modo anterior (sin colegio) no tienen caso familiar, ni contrato institucional, ni aviso: solo los términos personales.
- Los documentos no tienen versión simplificada para adolescentes; el reglamento exige información comprensible (**requiere revisión legal** para fijar el nivel).

## 6. Flujo del administrador del colegio

1. El operador crea el colegio; con acuerdos habilitados nace **inactivo** y se instala la serie institucional a partir de la plantilla del operador.
2. El operador verifica fuera de la plataforma la identidad y facultad del director y registra el resultado (`VERIFIED`, `DENIED`, `REVOKED`) con código de expediente y vigencia.
3. El director acepta el contrato desde su cuenta; solo entonces `mayActivateInstitution` permite activar el colegio.
4. Un administrador que no es director ve «La persona autorizada debe aceptar el contrato»; no puede aceptar.
5. Si cambia el director se registra una nueva facultad en la misma serie; no genera renovación para el resto.
6. El colegio registra por alumno el caso familiar (ver sección 5) y decide por su cuenta qué información entrega a las familias.

## 7. Qué afirma el producto frente a lo que hace

| Afirmación (aviso o guía) | Resultado de la revisión |
| --- | --- |
| «No se usa para publicidad, venta, correos promocionales ni entrenamiento de IA.» | No encontré nada en el código que lo contradiga. |
| «No se recopila IP ni dispositivo en el registro de acuerdos.» | Cierto para `agreement_runtime`. Pero el límite de intentos guarda un resumen SHA-256 de la IP del cliente 15 minutos, y Render y Neon conservan sus propios registros. No se menciona. |
| «Una constancia de haber recibido el aviso documenta la entrega.» | La API admite `ACKNOWLEDGE`, pero **la interfaz no lo ofrece** (H2). |
| «Cuando falte la autorización se limita la participación.» | Solo si el colegio registró el caso (H4). |
| Destinatarios, proveedores y regiones: «pendientes de publicación». | Hoy hay datos en Render (Ohio) y Neon (AWS us-east-2), es decir, en EE. UU. (`DEPLOY.md`), y la web carga fuentes de Google (H6). No figuran en ningún documento publicable. |

## 8. Hallazgos priorizados

| # | Hallazgo | Evidencia | Gravedad | Tipo |
| --- | --- | --- | --- | --- |
| H1 | `/privacidad` pide solo documentos `NOTICE`, y hay **dos** (privacidad y familiar). Con dos resultados la página muestra una lista de tarjetas en vez del aviso. El título de pestaña de esa pantalla también quedaba mal heredado (Tarea 2). | `agreement-documents.component.ts` (`filtered.length === 1`) y `publish-local-agreements.py` | Alta (UX) | Código, por inspección: **confirmar en el despliegue** |
| H2 | No hay forma de dar constancia de lectura del aviso desde la interfaz. | `institutional-agreements.html` solo gestiona `CONSENT` e `INSTITUTIONAL`; `access-terms.html` solo enlaza el aviso | Media | Código |
| H3 | Los menores aceptan por sí mismos los términos (`SELF`) sin distinción de edad. | `publish-local-agreements.py`, `AccessTermsComponent.canAccept` | **Alta** | **Requiere revisión legal** |
| H4 | Sin caso familiar no hay bloqueo ni aviso a la familia; no existe estado «sin revisar». | `AgreementService.academicHold` | **Alta** | Decisión de producto y revisión legal |
| H5 | Textos largos y formales, sin versión comprensible para alumnos. | `docs/acuerdos/*.md` | Media | Requiere revisión legal y redacción |
| H6 | La web carga Google Fonts (`fonts.googleapis.com`) en `index.html` y `styles.scss`: cada visita envía la IP a Google, también en el acceso. No consta en destinatarios. | `src/index.html:9`, `src/styles.scss:2` | Media | Código. Alojar las fuentes localmente es un cambio técnico simple |
| H7 | Datos de menores en servidores de EE. UU. (flujo transfronterizo). | `DEPLOY.md`, `render.yaml` | **Alta** | **Requiere revisión legal** |
| H8 | Los textos reales publicados no están en el repositorio; no puedo comprobar si siguen siendo borradores ni si faltan titular, domicilio y contacto. | `neon-inicializar.ps1`, `publish-local-agreements.py` | Alta | Verificar en el servicio |
| H9 | El titular es una persona natural: queda por revisar la inscripción del banco de datos ante la autoridad y el rol de encargado frente al colegio. | `terminos-de-uso.md` | Alta | **Requiere revisión legal** |
| H10 | Derechos ARCO y retiro solo por un correo (`{{CONTACTO}}`), sin plazo, sin canal en la aplicación y sin baja de cuenta. | `aviso-de-privacidad.md` | Media | Producto y revisión legal |
| H11 | Un cambio de condiciones solo se conoce al ser bloqueado; no hay aviso previo. | Sección 3 | Baja | Producto |
| H12 | La casilla «He leído y acepto» no exige abrir el documento. | `access-terms.html` | Baja | Decisión de producto |

## 9. Cotejo con la Ley N.° 29733 y su reglamento

La guía del repositorio (consultada el 26 de noviembre de 2026) cita la Ley 29733 (arts. 13, 14, 18 y 28) y el reglamento DS 016-2024-JUS (arts. 2 a 10 de consentimiento y 22 a 25 de capacidad, tutela, información comprensible y verificación digital), vigente desde el 31 de marzo de 2025. Con esas fuentes, lo que **sí** parece resuelto en el diseño: registro de prueba de la decisión con versión y huella, retirada separada por finalidad, y no deducir la edad del grado. Lo que **no puedo determinar** y marco para revisión legal:

1. Si la aceptación personal de los términos por un menor es válida y a qué edades debe intervenir la familia (H3).
2. Qué base de legitimación corresponde al tratamiento académico de menores y si basta el aviso previo del colegio (H4).
3. Condiciones del flujo transfronterizo a EE. UU. y del uso de proveedores (Render, Neon, Google Fonts) (H6, H7).
4. Inscripción del banco de datos, figura de responsable y encargado, y deberes del titular persona natural (H9).
5. Plazos y canal para derechos ARCO y conservación por categoría (H10).
6. Alcance legal de la «constancia de lectura» frente al consentimiento.

## 10. Decisiones que necesito antes de rediseñar (Tarea 3b)

1. **H1**: ¿`/privacidad` debe mostrar siempre el aviso de privacidad (y el aviso familiar en otra ruta), o una página con ambos documentos?
2. **H2**: ¿Se añade una constancia voluntaria de lectura del aviso desde la interfaz?
3. **H6**: ¿Alojo las fuentes localmente? No cambia el diseño y quita la transferencia a Google.
4. **H12**: ¿Mantengo una casilla única o exijo abrir el documento antes de habilitarla?
5. **H3/H4/H7/H9/H10**: son de revisión legal; no cambio comportamiento hasta que me indiques el resultado. La interfaz rediseñada puede quedar lista para esos cambios sin tocar las reglas del servidor.
6. ¿Confirmas que el rediseño (lectura cómoda, índice, progreso, aceptación clara y accesibilidad) se limita a la interfaz, sin alterar las reglas de bloqueo del servidor?

## 11. Decisiones confirmadas (6 de diciembre de 2026)

1. **H1.** `/privacidad` muestra siempre el aviso de privacidad. La información y autorizaciones para familias quedan en su propia ruta, con un enlace visible desde el aviso.
2. **H2.** No se añade constancia de lectura del aviso. Queda como mejora futura.
3. **H6.** Las fuentes de Google (incluido el icono Material Icons) se alojan localmente como assets, sin superar el presupuesto de 1 MB de la carga inicial.
4. **H12.** Casilla única, sin obligar a llegar al final del texto. El documento se muestra dentro de la pantalla de aceptación, con índice, ancho de lectura cómodo y barra de progreso, accesible por teclado.
5. **Alcance.** Solo interfaz: no cambian las reglas de bloqueo del servidor.

Siguen sin decisión, y sin cambios en el código: H3, H4, H7, H8, H9 y H10, que requieren revisión legal.
