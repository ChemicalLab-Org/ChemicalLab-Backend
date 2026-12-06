# Medición de software verde, diciembre de 2026

Campañas del 5 de diciembre de 2026 en el equipo de desarrollo: Intel Core i5-10300H (4 núcleos, 8 CPU lógicas), 16 GB de RAM, NVIDIA RTX 2060, Windows 11 Pro, Java 17.0.12, PostgreSQL 18 y Docker Desktop. Todas usan datos ficticios en clústeres desechables en loopback. Los JAR medidos son:

| JAR | Origen | SHA-256 |
| --- | --- | --- |
| Referencia (A) | backend `5bf5789`, antes de la PR #89 | `8f38491b3d8f20fd1e979fbd38c38e7bb63323afcc26780eca5f183e1e2ebc02` |
| Optimizado (B) | backend `cd28e78`, PR #89 | `66f84a9ae739d59d0e03ef7bc20cba27f6ce75ccdb641e45edb801c455fe0187` |
| `develop` | backend `be2c026`, con las PRs #95 y #96 | `844f32cc823bd2f062af5a36e7050c1d8d221beeb6237c051ad9158ed4f8ae38` |

El 6 de diciembre se añadieron [mediciones del servicio desplegado](#despliegue-real-en-render-y-neon-6-de-diciembre-de-2026), que son de tiempos y uso, no de energía.

Las herramientas están en `tools/` y registran su propio SHA-256 en cada resultado. La energía proviene de la interfaz EMI de Windows, dominios RAPL del paquete Intel ([método](medicion-local-emi.md)). Ninguna cifra de este documento es la energía de un servidor de Render o de Neon.

## Criterio 20: configuración controlada de medición

`tools/medicion-controlada.ps1` registra, aplica y restaura el estado del equipo. Cada campaña guarda el SHA-256 del registro aplicado.

```powershell
pwsh tools/medicion-controlada.ps1 -Accion Registrar -Salida config-inicial.json
pwsh tools/medicion-controlada.ps1 -Accion Aplicar -Salida config-controlada.json -Brillo 30
# … campañas …
pwsh tools/medicion-controlada.ps1 -Accion Restaurar -Salida config-controlada.json
```

| Variable | Política aplicada | Estado registrado |
| --- | --- | --- |
| Plan de energía | Fijo durante todas las campañas | Máximo rendimiento (`b9a7aa3e-…`) |
| Alimentación | Corriente alterna, sin carga de batería | CA conectada, 99 %, sin carga |
| Pantalla | Panel interno al 30 %, sin monitores externos | 30 %, solo el panel interno |
| Radios | Bluetooth apagado; Wi-Fi encendido porque lo usa la sesión que controla la medición | Bluetooth apagado, Wi-Fi encendido, bytes registrados |
| GPU dedicada | Sin carga asignada, fuera de RAPL | P8, sin aplicaciones de cómputo |
| Segundo plano | OneDrive detenido durante las campañas; procesos del usuario registrados; CPU ajena medida por ventana | Ver limitaciones |

**Limitación medida.** Con OneDrive detenido, la CPU ajena siguió alta: mediana de 13–16 s de CPU por ventana de 10 s, con la mayor parte en procesos protegidos que Windows no deja atribuir y en la herramienta que controlaba la medición. Docker Desktop arrancó además contenedores ajenos al proyecto. Por eso cada campaña mide la CPU ajena y la usa como covariable, en lugar de suponer un equipo en silencio.

## Criterios 12 y 22: campaña EMI/RAPL alternada

`tools/measure-energy-alternated.py` alterna A y B en el orden ABBAABBA, con una JVM nueva por fase, la misma base y un calentamiento idéntico. Cada fase tiene 8 bloques de 10 s de reposo seguidos de 10 s de carga, con 4 docentes a 3 lecturas por segundo de la ficha cerrada de 20 participantes y pool de 8. Fueron 32 bloques y 3840 respuestas por versión (64 bloques en total), con cuerpos idénticos entre versiones.

**Recursos (estables).**

| Indicador por respuesta | A | B | Cambio |
| --- | --- | --- | --- |
| Sentencias SQL | 41,1 | 19,1 | −53 % |
| CPU Java | 22,4 ms | 14,3 ms | −36 % |
| CPU PostgreSQL | 12,0 ms | 6,05 ms | −49 % |
| Latencia mediana | 23,6 ms | 12,7 ms | −46 % |
| Latencia p95 | 30,8 ms | 20,9 ms | −32 % |

**Energía incremental del paquete** (carga − reposo × duración relativa):

| Estadístico | Resultado |
| --- | --- |
| Mediana por respuesta | A 0,240 J · B 0,171 J |
| Diferencia media B − A | −0,126 J, IC 95 % [−0,440, +0,187] |
| Signo por pares adyacentes | −, +, −, + (efecto de posición: 0,353 J la primera fase del par frente a 0,114 J la segunda) |
| Correlación con la CPU ajena | r = 0,80 |
| ANCOVA ajustando por CPU ajena | B − A = −0,147 J/respuesta, IC 95 % [−0,333, +0,039], R² 0,66 |
| Coeficiente de la CPU ajena | 0,00717 J por ms de CPU (≈7,2 J por s de CPU) |

**Resultado.** El signo es negativo (B consume menos) en el agregado y en el ajuste, pero **el intervalo incluye el cero: no concluyente**. Los recursos sí bajan de forma estable. 14 bloques de A y 12 de B dieron energía incremental negativa, lo que muestra que el ruido de fondo supera la señal de una carga de 0,4 núcleos. La pendiente de 7,2 J por segundo de CPU se reutiliza como coeficiente marginal en el [SCI](sci-chemicallab.md).

## Criterio 23: atribución por proceso y perfilado

**Método.** `tools/windows-process-cpu.py` lee `GetProcessTimes` y `GetSystemTimes` al inicio y al fin de cada ventana. Agrupa la CPU en Java, PostgreSQL (todos los procesos del clúster), cliente de carga, muestreador, otros procesos atribuibles y CPU no atribuible. El modelo reparte la energía incremental del dominio según la CPU incremental de cada grupo respecto al reposo. Supone la misma energía por milisegundo de CPU en todos los procesos.

**Límites.** RAPL mide el paquete entero y no a cada proceso. Los procesos protegidos aparecen como CPU no atribuible. El modelo ignora frecuencia, estados C y memoria. En la clase sostenida la energía incremental del paquete fue negativa (−3,4 J en 290 s), así que el reparto solo indica proporciones de CPU y no energía atribuida.

**Perfilado.** Con `--jfr` y `--pg-stats` (1 minuto de reposo y 2 de carga de la clase de 30 alumnos):

| Fuente | Hallazgo |
| --- | --- |
| `pg_stat_statements` | La consulta con más tiempo total es `select id from evaluation_runtime.resources … for update` (332 llamadas, 1741 ms, ≈5 ms cada una). Serializa los guardados de respuestas sobre la fila de la evaluación. |
| `pg_stat_statements` | La consulta de derechos de autorización se ejecutó 7703 veces (1262 ms) y la de sesión 8380 veces. Hubo 16 083 `BEGIN READ ONLY`. La causa es la revalidación por destinatario en la difusión STOMP. |
| JFR, preparación de la clase | `BCrypt.streamtoword` ≈26 % de las muestras, Argon2 ≈18 %, carga de clases desde el JAR ≈16 %. `CompatiblePasswordEncoder` verifica ambos algoritmos en cada inicio de sesión. |
| JFR, carga estable | Solo 40 muestras de Java en 2 minutos: el estado estable es ligero. |

**Optimizaciones identificadas.** Están en [decisiones-verdes.md](decisiones-verdes.md#optimizaciones-identificadas-y-no-aplicadas): retirar la verificación BCrypt en instalaciones sin hashes heredados, evaluar `for share` en el guardado, y revalidar la difusión por lotes. No se implementaron en esta rama porque tocan autenticación, cierre de evaluaciones y revocación. La optimización aplicada y medida en esta sesión es el ajuste de la JVM y del pool del criterio 28.

## Criterio 25: carga sostenida de una clase

`tools/measure-class-sustained.py` (orquestador) y `tools/measure-class-sustained.mjs` (clientes). Escenario: 1 docente y 30 alumnos con el JAR `develop`.

- **Preparación.** El docente crea una pizarra y se conecta por STOMP. Publica una evaluación de un intento y la entrega a los 30 alumnos, que abren su intento. Publica y asigna un material. Los 30 alumnos se unen a la pizarra y se conectan.
- **Reposo.** 120 s solo con las 31 conexiones abiertas.
- **Carga.** 300 s:
  - el docente traza cada 2 s (difusión a 30 alumnos) y consulta el detalle de la pizarra cada 10 s;
  - cada alumno, de forma escalonada, guarda una respuesta cada 15 s y lee el material y el estado de la pizarra cada 30 s;
  - cada 60 s los 30 alumnos guardan a la vez.
- **Comprobación.** Al terminar se verifica que cada guardado confirmado quedó persistido con su auditoría.

**Ejecución nativa.** JVM con heap 256 MiB, SerialGC, pool 5, JFR activo y configuración controlada.

| Operación | n | Errores | Mediana | p95 | p99 | Máximo | > 2 s |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Difusión de trazo | 150 | 0 | 48,1 ms | 90,1 ms | 222 ms | 226 ms | 0 |
| Guardado de respuesta | 712 | 0 | 21,7 ms | 160,3 ms | 204 ms | 222 ms | 0 |
| Lectura de material | 296 | 0 | 6,9 ms | 14,9 ms | 33 ms | 47 ms | 0 |
| Estado de pizarra | 296 | 0 | 8,8 ms | 22,1 ms | 36 ms | 56 ms | 0 |
| Detalle docente | 30 | 0 | 15,3 ms | 38,0 ms | 64 ms | 64 ms | 0 |

Hubo 1484 operaciones y 712 guardados persistidos con auditoría, sin canales cerrados. El arranque tomó 17,1 s.

| Recurso | Reposo (31 sockets) | Carga |
| --- | --- | --- |
| CPU Java | 0,099 núcleos | 0,144 núcleos |
| CPU PostgreSQL | 0,025 núcleos | 0,059 núcleos |
| Conjunto de trabajo Java (Windows, con JFR) | media 532 MiB | media 564 MiB, máximo 594 MiB |
| Potencia media del paquete | 21,16 W | 21,15 W |
| Base | | 43 016 commits, 6,07 M filas devueltas, 99,9 % de aciertos de caché |

**Energía.** La potencia del paquete fue la misma en reposo y en carga. La energía incremental de la clase no es distinguible del fondo de este equipo, que consumía ≈1,6 núcleos. Se reporta como no detectable y no como cero.

**Presupuesto de 2 s.** Se cumple en las cinco operaciones con margen: el máximo fue 226 ms. La ejecución con límites de Render está en el criterio 28.

## Criterio 28: backend en 512 MB

`tools/measure-render-limits.py` ejecuta el JAR `develop` en `eclipse-temurin:17-jre` con `--memory=512m --memory-swap=512m` (sin swap) y la CPU limitada por cgroup. PostgreSQL 18 corre en otro contenedor y la base se restaura en cada ejecución. Mide arranque en frío (hasta el primer `/api/health` = UP), CPU del cgroup hasta estar listo, memoria del cgroup al estar listo y pico (`memory.peak`), eventos de memoria y OOM. Después ejecuta 2 minutos de la clase de 30 alumnos contra el contenedor.

Variantes. Las opciones de Spring se pasan como argumentos y equivalen a las variables de `render.yaml`. El harness usa el perfil `dev` porque `prod` exige credenciales externas; la configuración de recursos es la misma.

| Variante | JVM | Pool / hilos Tomcat / Swagger |
| --- | --- | --- |
| defecto | Ergonomía de la JVM: heap máximo del 25 % del contenedor, G1 o Serial según CPU | 10 / 64 / activo |
| ligero | `-Xss512k -XX:MaxMetaspaceSize=192m -XX:ReservedCodeCacheSize=64m -XX:+UseSerialGC -XX:MaxRAMPercentage=50` | 5 / 32 / desactivado |
| ligero-c1 | ligero + `-XX:TieredStopAtLevel=1` (solo compilador C1) | 5 / 32 / desactivado |
| minimo | base de ligero con `-Xmx96m` | 4 / 24 / desactivado |
| minimo-c1 | minimo + `-XX:TieredStopAtLevel=1` | 4 / 24 / desactivado |
| minimo-64 | base de ligero con `-Xmx64m` | 4 / 24 / desactivado |

La clase es la del criterio 25 abreviada: 20 s de reposo y 120 s de carga, con la misma preparación (31 inicios de sesión, pizarra, evaluación y material).

| Variante | CPU | Arranque en frío (s) | CPU hasta listo (s) | Memoria al estar listo (MiB) | Pico (MiB) | CPU de la clase (s) | Clase | Guardado p95 / máx. (ms) | Trazo p95 / máx. (ms) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| defecto | 1 | 48,5 | 46,8 | 356 | 436 | 60,0 | 578 operaciones, 0 errores | 520 / 785 | 353 / 709 |
| ligero | 1 | 44,9 | 42,1 | 344 | 511 | 55,8 | 578, 0 errores | 560 / 752 | 244 / 755 |
| **ligero-c1** | 1 | 34,0 | 25,4 | 292 | 426 | 31,7 | 578, 0 errores | 423 / 529 | 164 / 547 |
| minimo | 1 | 41,2 | 39,1 | 312 | 390 | 57,0 | 578, 0 errores | 594 / 817 | 298 / 823 |
| **minimo-c1** | 1 | 26,1 | 21,2 | 272 | 318 | 44,2 | 578, 0 errores | 760 / 886 | 387 / 900 |
| minimo-64 | 1 | 67,1 | 63,2 | 285 | 299 | — | Falla: primer inicio de sesión 500 | — | — |
| **ligero-c1** | 0,5 | 42,5 | 20,6 | 294 | 425 | 31,7 | 578, 0 errores | 622 / 831 | 334 / 934 |
| ligero-c1 | 0,25 | 81,2 | 19,6 | 285 | 423 | 32,5 | 578, 3 por encima de 2 s (1 trazo, 2 guardados) | 1394 / 2003 | 896 / 2010 |
| ligero | 0,1 | 531,6 | 51,8 | 341 | 359 | — | Falla: inicio de sesión 500 | — | — |
| ligero-c1 | 0,1 | 257,0 | 25,1 | 285 | 295 | — | Falla: inicio de sesión 503 `AUDIT_UNAVAILABLE` | — | — |
| minimo-c1 | 0,1 | 330,6 | 32,1 | 269 | 280 | — | Falla: inicio de sesión 500 | — | — |

Ninguna ejecución registró eventos `max`, `oom` ni `oom_kill` del cgroup.

**Inicio de sesión con 0,1 CPU.** Una sonda aparte (ligero-c1, 0,1 CPU, arranque en 271,9 s) hizo 8 inicios de sesión secuenciales de alumnos distintos. El primero devolvió 503 `AUDIT_UNAVAILABLE` a los 14,4 s. Los siguientes tardaron entre 2,47 y 3,49 s; uno devolvió 500 a los 3,9 s. El registro DEBUG del resolutor de excepciones mostró `org.hibernate.TransactionException: Transaction timeout expired`: la verificación Argon2id + BCrypt no cabe en el plazo transaccional de 3 s con esa cuota. Los 8 inicios consumieron 3,4 s de CPU (≈0,43 s cada uno). Con 64 MiB de heap el inicio de sesión también devolvió 500; la causa no quedó registrada (Argon2id reserva 19 MiB por verificación, lo que es coherente con falta de heap, sin confirmarlo).

**Resultado.**

- **Memoria.** 512 MB bastan. La configuración mínima medida que completa la clase es **minimo-c1** (heap de 96 MiB, pico de 318 MiB). La elegida para `render.yaml` es **ligero-c1** (pico de 426 MiB) porque usa 28 % menos CPU en la clase (31,7 frente a 44,2 s) y responde más rápido. minimo-c1 queda como alternativa si Render registra reinicios por memoria.
- **CPU.** Solo con el compilador C1, la CPU hasta estar listo baja de 42,1 a 25,4 s (−40 %) y la de la clase de 55,8 a 31,7 s (−43 %) frente a ligero. La JVM deja de gastar CPU en compilar con C2 un servicio que vive minutos u horas.
- **Arranque en frío.** 34,0 s con 1 CPU, 42,5 s con 0,5 y 257 s con 0,1 (ligero-c1).
- **Mínimo de CPU para la clase.** 0,5 CPU cumple el presupuesto de 2 s sin errores. 0,25 lo roza (3 de 578 operaciones lo superan). **Con una cuota estricta de 0,1 CPU, la del plan gratuito si Render no permite ráfagas, el inicio de sesión falla.** Render no documenta si permite ráfagas, así que debe comprobarse en el servicio real antes de la primera clase.
- **Fallos observados.** Un `TransactionException` de Hibernate se responde como 500 genérico en lugar del 503 `QUERY_TIMEOUT` que reciben los plazos de Spring, y el manejador genérico no registra la excepción. Se documenta para su revisión; no se cambia en esta rama.

**Límites del ensayo.** `--cpus=0.1` limita la cuota de CFS a 10 ms por cada 100 ms. Render no documenta si su 0,1 CPU es una cuota estricta o admite ráfagas ([detalle](proveedores-energia-render-neon.md#render)). La memoria del cgroup incluye la caché de páginas del JAR, que el núcleo puede liberar, así que un pico cercano a 512 MiB sin eventos `max` ni `oom` no indica un OOM inminente. La red es local: la latencia entre Render y Neon, y desde Perú, se suma en el hosting real.

## Despliegue real en Render y Neon, 6 de diciembre de 2026

Backend en Render gratuito (Docker, 0,1 CPU y 512 MB, Ohio; rama `develop`, commit `87eead8`) y Neon gratuito (AWS US East 2, Ohio; Postgres 18). Las horas son de Perú (GMT−5). Las capturas de los paneles se conservan fuera del repositorio y se citan por su nombre de archivo.

### Arranque en frío

`tools/supervision-verde.py` (solo `/api/health`, `--muestras 3 --limite 600`) con 17 minutos de reposo antes de cada medición. El servicio estaba dormido las tres veces.

| Medición | Hora de la respuesta | Primer 200 | Spring Boot según Render (`Started … in`) | Instancia | En caliente, mediana / máximo |
| --- | --- | --- | --- | --- | --- |
| 1 | 04:14 | 114,4 s | 99,5 s | `pp429` | 200 / 429 ms |
| 2 | 04:33 | 114,5 s | 100,3 s | `xvxcv` | 197 / 426 ms |
| 3 | 04:52 | 115,4 s | 102,0 s | `pczkf` | 178 / 195 ms |

De los ≈115 s, ≈100 s son el arranque de Spring Boot y el resto corresponde a despertar la instancia (resta, no medición directa). Los registros están en `render-logs-started-tiempos-de-arranque.png`.

El contenedor local con una cuota estricta de 0,1 CPU había dado 257 s. Render arrancó en menos de la mitad; no se sabe por qué (no documenta si admite ráfagas y no se obtuvieron métricas de CPU).

### Escalado a cero

- **Render.** Tras el reposo, cada petición creó una instancia nueva. Los eventos del servicio no registran la suspensión por inactividad.
- **Neon.** *Monitoring → System operations* muestra seis pares *Start compute* / *Suspend compute* entre el 5 de diciembre a las 21:32 y el 6 a las 05:12, todos correctos (`neon-system-operations-1.png`, `-2.png`). Los intervalos activos suman 358 min; a 0,25 CU son 1,49 CU-h, la cifra del *Overview*. No todos los ciclos se atribuyen a la demanda de la aplicación.

Es escalado entre cero y una instancia. No hay autoescalado horizontal (el plan gratuito de Render no admite escalado) ni se observó un cambio de tamaño en Neon.

### Uso informado por los proveedores

| Dato | Valor | Fuente |
| --- | --- | --- |
| Neon, cómputo desde el 5 de diciembre | 1,49 CU-h | `neon-overview-ohio-free-uso.png` |
| Neon, almacenamiento / historial / transferencia | 38,37 MB / 1,49 MB / 1,99 MB | misma captura |
| Neon, retención del historial | 6 horas | `neon-overview-uso-y-retencion-6h.png` |
| Render, salida de red del mes | 6 MB | `render-metrics-network-uso-del-mes.png` |

Son datos de uso de recursos. Ninguno es energía ni carbono y no se incorporaron al [SCI](sci-chemicallab.md), que sigue siendo una estimación.

### Límites

- Un solo día: no es una serie periódica ni demuestra una tendencia.
- La latencia se midió desde el equipo del operador y solo contra la sonda de vida, que no consulta la base.
- No se midieron en Render los inicios de sesión, la pizarra ni la memoria, ni el arranque en frío de Neon visto desde la aplicación.
- No se verificó qué variables de entorno tiene el servicio. Su nombre y su rama difieren de los de `render.yaml`, así que no se afirma que use la configuración `ligero-c1`.

### Efecto en la matriz de software verde

La matriz de 46 criterios pasa de 29 Sí · 16 No · 1 NA a **30 Sí · 14 No · 2 NA**.

| Criterio | Estado | Motivo |
| --- | --- | --- |
| 8. Infraestructura elegida por eficiencia y renovables | No | No consta que las renovables decidieran la elección. |
| 26. Proveedores comprometidos con renovables | No | Render no publica un compromiso propio ([proveedores](proveedores-energia-render-neon.md)). |
| 27. Sin servidor o con autoescalado | **Sí** | Escalado a cero observado en Render y Neon, con el alcance descrito arriba. |
| 30. Consolidación de centros de datos, si no hay nube | **NA** | El despliegue evaluado está en la nube. |
| 32. Supervisión periódica de energía y huella | No | Tres mediciones de un día; el workflow semanal no está instalado y no hay datos de energía. |
| 34. Electricidad de baja intensidad de carbono | No | Sin factor verificado de Ohio ni del SEIN. |
| 35. Fuentes de energía renovable | No | El emparejamiento anual de Amazon no acredita el suministro. |
| 36. Herramientas del proveedor para medir el impacto | No | Informan uso de recursos, no impacto. |
| 38. Optimización con datos de supervisión | No | Los ajustes de JVM, pool, hilos y plazos salieron de mediciones locales; falta un ciclo en operación. |
