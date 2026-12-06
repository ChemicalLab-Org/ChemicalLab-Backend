# Intensidad de carbono del software (SCI) de ChemicalLab

Cálculo del 5 de diciembre de 2026 según la especificación Software Carbon Intensity de la Green Software Foundation, publicada como ISO/IEC 21031:2024 ([especificación SCI](https://github.com/Green-Software-Foundation/sci/blob/main/SPEC.md)). **Es una estimación parcial.** Usa recursos medidos en esta sesión, pero la energía de la frontera completa y la intensidad eléctrica verificada de la región todavía faltan. No se debe presentar como huella medida.

## Fórmula y unidad funcional

SCI = (E × I + M) por R

- **R, unidad funcional.** Una sesión de clase de 40 minutos con un docente y 30 alumnos que usan la pizarra, guardan respuestas de una evaluación y leen contenidos. Es el escenario de la [carga sostenida](software-verde-medicion-2026-12.md#criterio-25-carga-sostenida-de-una-clase) medida localmente.
- **E, energía.** kWh consumidos por los componentes del software durante R.
- **I, intensidad de carbono.** gCO2e/kWh de la electricidad que alimenta cada componente. La especificación pide un valor basado en la ubicación.
- **M, emisiones incorporadas.** Parte de la fabricación del hardware atribuible a R.

## Frontera

| Componente | Incluido en el cálculo | Fuente del dato |
| --- | --- | --- |
| Backend Java (Render, Ohio) | Sí, por tiempo de CPU | Medido: CPU por proceso y cgroup |
| PostgreSQL (Neon, `aws-us-east-2`) | Sí, por tiempo de CPU | Medido en local: CPU del clúster |
| Arranque en frío del backend al despertar | Sí | Medido: CPU del contenedor de 512 MB hasta la primera respuesta |
| Plataforma (memoria reservada, hipervisor, red interna, refrigeración) | No | Variable faltante: Render y Neon no publican energía ni PUE |
| 31 navegadores y pantallas | No | Variable faltante: sin medición en equipos de colegio |
| Red (Internet, Wi-Fi de los colegios) | No | Variable faltante |
| Emisiones incorporadas M | No | Variable faltante: hardware del proveedor desconocido |

## Datos y supuestos

**Tiempo de CPU por clase.** Proviene de la carga sostenida nativa: Java 0,144 núcleos y PostgreSQL 0,059 núcleos de media durante 5 minutos de carga. Proyectado a 40 minutos da 487 s de CPU. Se suman un arranque en frío con la configuración de `render.yaml`, medido en un contenedor de 512 MB (25,4 s de CPU), y 31 inicios de sesión a ≈0,43 s de CPU cada uno (13,3 s, de la sonda con 0,1 CPU). **Total: ≈526 s de CPU por clase.** Supuesto: el ritmo de 5 minutos se mantiene durante los 40. La clase simulada es intensa porque los 30 alumnos tienen una evaluación abierta y la pizarra activa a la vez.

**Energía por segundo de CPU.** Es la pendiente de la regresión de la energía del paquete Intel (RAPL) sobre la CPU ajena, en la [campaña alternada](software-verde-medicion-2026-12.md#criterios-12-y-22-campaña-emirapl-alternada): **7,17 J por segundo de CPU** en un Intel Core i5-10300H. Es un coeficiente marginal del dominio del paquete en ese equipo. No incluye memoria fuera de DRAM, disco, fuente ni refrigeración. El hardware de Render y Neon es desconocido.

**E estimada (servidores, CPU marginal).** 526 s × 7,17 J/s ≈ 3,77 kJ ≈ **0,00105 kWh por clase**.

**I candidata.** eGRID2023 de la EPA, subregión RFCW: 916,054 lb CO2e/MWh ≈ **415,5 gCO2e/kWh** ([eGRID summary data](https://www.epa.gov/egrid/summary-data)). Es una media anual de generación, no un valor marginal ni horario. **No se verificó en una fuente legible que Ohio pertenezca a RFCW** ([detalle](proveedores-energia-render-neon.md#intensidad-de-carbono-de-la-red)). El emparejamiento renovable anual de Amazon es un instrumento de mercado y la especificación SCI no lo admite para reducir I.

**Resultado parcial.** 0,00105 kWh × 415,5 g/kWh ≈ **0,44 gCO2e por clase** en la frontera de CPU de los servidores. M y el resto de la frontera no están incluidos.

## Incertidumbre y sensibilidad

| Factor | Efecto sobre el resultado parcial |
| --- | --- |
| Coeficiente J/s de CPU del hardware real | Desconocido. El valor local es marginal. Asignar también el reposo del paquete de ese equipo (≈19 W entre 8 CPU lógicas, unos 2,4 J/s adicionales) llevaría a ≈9,6 J/s, un **+34 %**. |
| Sobrecarga del centro de datos (PUE) | Sin dato publicado. **Escenarios** ilustrativos no medidos: ×1,2 o ×1,5. |
| Intensidad horaria real de Ohio | Sin serie. La media anual puede diferir de la intensidad en el horario de clase. |
| Intensidad de la clase | Si la carga es la mitad que la simulada, la parte proporcional (487 s) se reduce a la mitad. |
| Número de despertares | Cada arranque en frío adicional suma ≈25 s de CPU (≈0,02 gCO2e con los mismos supuestos). |
| Compilador de la JVM | La clase nativa se midió con C2. En el contenedor, C1 redujo la CPU de la clase un 43 %; aplicado a la parte proporcional, E bajaría a ≈0,00063 kWh. No se midió con la misma clase de 5 minutos. |

## Variables que faltan para un informe conforme

1. **Intensidad eléctrica verificada** de la región de Render y de Neon (Ohio) y, para los clientes, del Sistema Eléctrico Interconectado Nacional del Perú. No se obtuvo un factor oficial del MINAM.
2. **Energía de la frontera completa**: plataforma (memoria reservada, hipervisor, almacenamiento de Neon, PUE), red y dispositivos de los 31 participantes. Los proveedores no exponen energía al cliente.
3. **Emisiones incorporadas M** del hardware del proveedor y de los dispositivos, con su vida útil y su porcentaje de reserva.
4. **Uso real**: duración, número de clases, despertares y alumnos por clase en el piloto, para sustituir el escenario simulado.

Los parámetros vigentes están en [sci-chemicallab.json](sci-chemicallab.json). La [supervisión periódica](../tools/supervision-verde.py) los adjunta a cada registro marcados como estimación.
