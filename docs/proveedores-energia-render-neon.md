# Render, Neon y AWS: energía, regiones y medición

Consulta de fuentes primarias del 5 de diciembre de 2026 para el despliegue gratuito previsto (backend en Render, región Ohio; PostgreSQL en Neon, región AWS US East (Ohio); frontend como sitio estático de Render). Las citas son literales y breves. «No encontrado» significa que el texto revisado no lo afirma; no se infiere.

## Render

| Afirmación | Fuente | Cita |
| --- | --- | --- |
| Compromiso propio de energía renovable, carbono o sostenibilidad | [Trust](https://render.com/trust), [Security](https://render.com/security), [About](https://render.com/about), [Regions](https://render.com/docs/regions) | **No encontrado.** Las páginas de confianza y seguridad listan subprocesadores, sin compromisos ambientales. |
| Región Ohio disponible | [Regions](https://render.com/docs/regions) | «Ohio, USA» |
| Proveedor o centro de datos de la región Ohio | [Regions](https://render.com/docs/regions), [Security](https://render.com/security) | **No encontrado.** Solo figura AWS como subprocesador, sin vínculo con una región: «Amazon Web Services (AWS) \| Hosting / Cloud Platform». |
| Plan gratuito | [Free](https://render.com/docs/free) | «`free`: 0.1 CPU / 512 MB RAM» |
| Suspensión por inactividad | [Free](https://render.com/docs/free) | «goes 15 minutes without receiving any inbound traffic» |
| WebSocket cuenta como tráfico | [Free](https://render.com/docs/free) | «This includes both HTTP requests and WebSocket messages from existing connections.» |
| Arranque al volver a recibir tráfico | [Free](https://render.com/docs/free) | «This process takes about one minute.» |
| Horas gratuitas | [Free](https://render.com/docs/free) | «750 Free instance hours to each workspace per calendar month» |
| Uso en producción | [Free](https://render.com/docs/free) | «Do not use them for production applications.» |
| CPU 0,1: cuota estricta o con ráfagas | [Compute plans](https://render.com/docs/compute-plans), [Web services](https://render.com/docs/web-services) | **No encontrado.** |
| Puerto | [Web services](https://render.com/docs/web-services) | «The default value of `PORT` is `10000`» |
| Métricas de CPU y memoria | [Service metrics](https://render.com/docs/service-metrics) | «View any service's usage metrics from its Metrics page» |
| Métricas de energía o carbono | [Service metrics](https://render.com/docs/service-metrics) | **No encontrado.** |
| Sitio estático gratuito | [Static sites](https://render.com/docs/static-sites) | «Static sites are fast and free to deploy.» |

## Neon

| Afirmación | Fuente | Cita |
| --- | --- | --- |
| Nube | [Regions](https://neon.com/docs/introduction/regions) | «Neon projects deploy to AWS regions.» |
| Región Ohio | [Regions](https://neon.com/docs/introduction/regions) | «AWS US East (Ohio): `aws-us-east-2`» |
| Plan gratuito: cómputo y almacenamiento | [Plans](https://neon.com/docs/introduction/plans) | «100 CU-hours/project» · «1 GB/project» |
| Escala a cero en el plan gratuito | [Plans](https://neon.com/docs/introduction/plans) | «5 min inactivity; cannot disable» |
| Reactivación | [Scale to zero](https://neon.com/docs/introduction/scale-to-zero) | «reactivates automatically within a few hundred milliseconds» |
| Conexiones abiertas ociosas y suspensión | [Scale to zero guide](https://neon.com/docs/guides/scale-to-zero-guide) | **No encontrado.** La guía solo nombra como excepción «a connected logical replication subscriber». |
| Pooler | [Connection pooling](https://neon.com/docs/connect/connection-pooling) | «Neon uses PgBouncer in transaction mode» |
| Compromiso propio de renovables o sostenibilidad | [neon.com](https://neon.com/), [Regions](https://neon.com/docs/introduction/regions), [Plans](https://neon.com/docs/introduction/plans) | **No encontrado.** |

## AWS y Amazon

| Afirmación | Fuente | Cita |
| --- | --- | --- |
| Electricidad renovable emparejada | [Amazon Sustainability](https://sustainability.aboutamazon.com/) | «100% of electricity consumed by Amazon was matched with renewable energy sources in 2025» |
| Objetivo de cero neto | [Amazon Sustainability](https://sustainability.aboutamazon.com/) | «Reach net-zero carbon emissions by 2040» |
| Herramienta de huella del cliente | [AWS Sustainability console](https://aws.amazon.com/aws-cost-management/aws-customer-carbon-footprint-tool/) | «Filter and view your estimated environmental impact by AWS Region» (requiere iniciar sesión en la cuenta AWS) |
| Acceso para clientes de Render o Neon | misma página | **No encontrado.** La consola es de la cuenta AWS titular; ChemicalLab no la tendría. |
| Datos de us-east-2 u Ohio, PUE global o regional | [Data centers](https://aws.amazon.com/sustainability/data-centers/), [Region selection](https://docs.aws.amazon.com/wellarchitected/latest/sustainability-pillar/region-selection.html) | **No encontrado.** |

## Intensidad de carbono de la red

| Dato | Fuente | Valor |
| --- | --- | --- |
| eGRID2023, subregión RFCW, tasa total de salida CO2e | [EPA eGRID summary data](https://www.epa.gov/egrid/summary-data) (rev. 2, 12 de junio de 2025) | 916,054 lb/MWh ≈ 415,5 gCO2e/kWh (conversión propia, 1 lb = 453,592 g) |
| Pertenencia de Ohio a RFCW | [Maps](https://www.epa.gov/egrid/maps), [Power Profiler](https://www.epa.gov/egrid/power-profiler) | **No verificado** en texto legible: el mapa es una imagen y el perfilador se carga con JavaScript. |
| Factor oficial del SEIN de Perú (clientes) | [Huella de Carbono Perú](https://huellacarbonoperu.minam.gob.pe/), [MINAM](https://www.gob.pe/minam) | **No obtenido.** La primera URL devolvió una página por defecto del servidor y la segunda, HTTP 418. |

## Consecuencias para la matriz

- **Criterio 26 (proveedores con renovables).** Render no publica un compromiso propio. Neon tampoco en las páginas revisadas. El compromiso verificable es el de Amazon, como infraestructura de Neon, y es un emparejamiento anual de electricidad, no un suministro horario en Ohio. El criterio queda pendiente del hosting y de una decisión documentada con esta información.
- **Criterios 34 y 35 (baja intensidad y renovables).** Falta la intensidad horaria o, al menos, la anual verificada de la región, y la de los dispositivos de los colegios en Perú. El valor RFCW sirve solo como candidato en el [SCI](sci-chemicallab.md).
- **Criterio 36 (herramientas del proveedor).** Render ofrece métricas de CPU y memoria por servicio y Neon de uso de cómputo. Ninguno ofrece energía ni carbono al cliente. Al desplegar se registrarán esas métricas junto con la [supervisión periódica](../tools/supervision-verde.py).
- **Elección de región.** Neon `aws-us-east-2` y Render Ohio están en la misma zona geográfica, lo que evita tráfico entre regiones para cada consulta. La región de Render no se puede cambiar después de crear el servicio.
