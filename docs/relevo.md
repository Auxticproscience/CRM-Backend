# CRM ProScience | Relevo del backend

El backend importa dos reportes de Siesa CRM desde OneDrive, actualiza PostgreSQL y publica los datos que consulta el [frontend](https://github.com/Auxticproscience/CRM-Frontend/blob/docs/relevo-crm/docs/relevo.md). La descarga desde Siesa y el reemplazo en OneDrive siguen a cargo del equipo. La programación diaria forma parte de esta aplicación Spring Boot.

## Operación diaria

1. En Siesa CRM exportar **Actividades** y **Cotizaciones** en Excel, desde el primer hasta el último día del mes en curso. El 17 de diciembre se selecciona del 1 al 31 de diciembre. Al cambiar de mes, ajustar ambas fechas.
2. En la carpeta privada **CRM** de OneDrive reemplazar los dos archivos existentes conservando sus nombres. Comprobar que la sincronización terminó antes de las **8:00 a. m. de Colombia**. Los nombres deben comenzar por `ges_` para Actividades y `cot_` para Cotizaciones y terminar en `.xlsx`. El guion bajo es obligatorio.
3. Después de la ejecución, confirmar por separado en el historial la hora, el nombre y las notas de cada carga. Verificar en la interfaz un registro conocido de cada reporte con las fechas correctas.

**No usar una exportación parcial de gestiones para corregir una sola fila.** Si el archivo contiene gestiones de los días 2 y 10, el backend también revisa los días intermedios. Una gestión del día 5 que falte en el Excel puede eliminarse de PostgreSQL. Esto también aplica a la carga manual por API.

## Infraestructura de producción

El frontend Angular se publica en **Vercel** y consulta la API del backend alojado en **Render**. El backend ejecuta la importación diaria y guarda los datos en **Neon** (PostgreSQL).

En Render, revisar `DB_URL`, `DB_USER` y `DB_PASS` para la conexión con Neon y `URL_FRONT` para el origen permitido de Vercel. Mantener las credenciales fuera de GitHub.

## Cierre mensual

**Procedimiento actual.** El equipo únicamente comprueba que las gestiones y cotizaciones del mes hayan quedado guardadas.

**Recomendación para el relevo.** Los movimientos registrados en Siesa después de la última exportación del mes pueden quedar fuera cuando se reemplazan los archivos por los del mes siguiente. Si falta información, comparar la hora de exportación con los últimos movimientos de Siesa y revisar las notas de ambas cargas antes de decidir si se requiere un reproceso. Evitar cargas parciales de gestiones.

## Qué ocurre a las 8:00 a. m.

- [SchedulerService](../src/main/java/com/crm/zonas/service/SchedulerService.java) usa la zona `America/Bogota`. [application.properties](../src/main/resources/application.properties) define el valor predeterminado de `CRM_SYNC_CRON` como `0 0 8 * * *`. El valor `-` pausa el disparo automático. Mantener una instancia con el programador activo para evitar ejecuciones simultáneas.
- [OneDriveService](../src/main/java/com/crm/zonas/service/OneDriveService.java) obtiene un token de aplicación mediante OAuth 2.0 con `client_credentials`. Consulta los elementos de la carpeta del usuario configurado mediante Microsoft Graph, filtra archivos Excel y los ordena por última modificación descendente.
- Se descarga por ID el primer archivo de cada prefijo reconocido, sin distinguir mayúsculas. La selección depende de la modificación en OneDrive. No comprueba que el archivo sea de hoy ni que corresponda al mes actual. Un archivo antiguo puede volver a procesarse. El prefijo `ped_` genera una advertencia y se ignora.
- Cada importador procesa su archivo en una transacción. Si uno falla, el programador registra el error y puede continuar con el otro. El contador final corresponde a archivos seleccionados y puede incluir fallos o archivos ignorados.

## Estructura de los Excel

Apache POI lee la **primera hoja**, omite la fila 1 y busca los campos por posición desde la fila 2. Al cambiar el diseño de Siesa, comparar las columnas con las constantes `COL_*` de cada importador antes de cargar. Un encabezado correcto en otra posición puede producir datos incorrectos.

| Columna | Actividades | Cotizaciones |
| --- | --- | --- |
| A | Fecha de creación | Fecha de creación |
| B | Descripción | Notas del pedido |
| C | Nombre o asunto | Número de cotización |
| D | Propietario | Propietario |
| E | Lugar | Creado por |
| F | Cliente | Valor total |
| G | Se omite | Tipo de cliente |
| H | Estado | Facturar a |
| I | Tipo | Centro de operación |
| J–L | — | Fecha de entrega, lista de precios, punto de envío |
| M–P | — | Subtotal, valor bruto, impuestos, descuentos |
| Q–T | — | Condición de pago, pedido ERP, ID de fila ERP, vendedor |
| U–V | — | Porcentaje y valor del descuento global |

### Gestiones

[GestionesExcelParserService](../src/main/java/com/crm/zonas/service/GestionesExcelParserService.java) requiere fecha válida, nombre y propietario. Descarta duplicados exactos dentro del archivo. Si ninguna fila es válida, conserva la tabla de actividades y registra el resultado.

La identidad combina fecha y hora, descripción, nombre, propietario, lugar y cliente. Para comparar los textos se ajustan espacios y mayúsculas. Si solo cambian estado o tipo, se conserva el ID. Un cambio de identidad puede generar una inserción y una eliminación.

El [repositorio de actividades](../src/main/java/com/crm/zonas/repository/ActividadRepository.java) busca desde la medianoche del primer día válido hasta la medianoche posterior al último día válido, excluyendo ese límite final. El importador elimina las actividades sin correspondencia dentro del intervalo y conserva las de fuera. El intervalo depende de las filas válidas, incluso si se pidió el mes completo en Siesa. Revisar las filas inválidas junto con el número de eliminaciones.

### Cotizaciones

[CotizacionesParserService](../src/main/java/com/crm/zonas/service/CotizacionesParserService.java) requiere número, propietario, creador, fecha de creación y valor total. Usa el número normalizado para identificar la cotización. Omite números repetidos en el mismo archivo, inserta los nuevos y actualiza los que cambiaron. Conserva las cotizaciones ausentes del reporte. Si el pedido ERP está vacío, guarda un valor nulo.

## API y verificación

Rutas relativas al origen del backend. El frontend configura ese origen en `CRM_API_URL`.

| Método y ruta | Uso |
| --- | --- |
| GET `/api/actividades` | Devuelve una lista. Admite `propietarioId`. El frontend filtra las fechas en memoria. |
| GET `/api/cotizaciones` | Admite `propietarioId`, `clienteId`, `centroId`, `desde`, `hasta`, `page` y `size`. Fechas AAAA-MM-DD. Empieza en página 0 con 50 filas por defecto. Angular solicita 200 por página. |
| GET `/api/cotizaciones/{id}` | Consulta por ID interno. |
| GET `/api/actividades/historial-cargas` | Las diez últimas cargas globales. Revisar el prefijo porque también pueden aparecer cotizaciones. |
| GET `/api/cotizaciones/historial-cargas` | Filtra por `cot_` después de tomar las diez últimas cargas globales. Puede devolver menos de diez. |
| POST `/api/onedrive/ejecutar` | Repite el proceso completo sobre los archivos más recientes de OneDrive. Puede modificar ambos módulos. |
| POST `/api/excel/cargar` | Procesa un solo archivo mediante multipart, campo `file`, máximo 20 MB. Aplica las mismas reglas de conciliación. |

El historial devuelve `id`, `nombreArchivo`, `fechaCarga`, `registrosCargados`, `registrosOmitidos` y `notas`. Los cargados suman inserciones y actualizaciones. Cero cargados puede significar que todo seguía igual. Revisar las notas para distinguir filas sin cambios, inválidas, duplicadas y gestiones retiradas.

## Diagnóstico y recuperación

| Síntoma | Comprobación y acción |
| --- | --- |
| No hay cargas recientes | Consultar los registros del servicio desde la hora prevista. Verificar que estuviera activo, el cron, el acceso de la aplicación a Graph, el usuario y la carpeta. |
| Solo se actualizó un módulo | Buscar el nombre seleccionado en el registro del programador. Revisar prefijo, extensión, orden de columnas y campos obligatorios. |
| Se subieron los archivos tarde | La subida no dispara la importación. Si se necesita actualizar antes del siguiente ciclo, verificar los dos archivos y coordinar una ejecución manual sin solaparla con otra. |
| Faltan gestiones | Comparar el intervalo y las bajas de las notas con el reporte completo de Siesa. Corregir la exportación antes de repetir. Si se eliminaron registros, comprobar sus identificadores y relaciones tras recuperar los datos. |
| El POST de OneDrive responde 200 pero faltan datos | El programador captura errores internamente. Revisar el registro de cada archivo y ambos historiales. Una respuesta HTTP exitosa por sí sola no confirma la importación. |

## Entorno y pruebas de relevo

Seguir el [README de despliegue](../README.md) para las variables, Docker y Render. El [build](../build.gradle.kts) usa Java 25, Spring Boot 4.2.0 y Apache POI 6.0.0. Para una prueba aislada usar PostgreSQL de pruebas con el esquema existente, variables de prueba y `CRM_SYNC_CRON=-`. Hibernate valida el esquema al arrancar. Mantener las credenciales fuera del repositorio.

```bash
docker build -t crm-backend-relevo .
docker run --rm --env-file /ruta/privada/crm-pruebas.env -e CRM_SYNC_CRON=- -p 127.0.0.1:8080:8080 crm-backend-relevo
```

En otra terminal, consultar `http://127.0.0.1:8080/actuator/health/readiness` para comprobar la aplicación y PostgreSQL. La conexión a Graph se verifica por separado.

**Pruebas propuestas para una base desechable con archivos ficticios**

1. Importar dos veces el mismo reporte por módulo. La segunda carga debe mostrar registros sin cambios y no duplicar las filas.
2. Cambiar solo el estado de una actividad y agregar pedido ERP a una cotización. Comprobar que se mantienen los IDs y se actualizan las tarjetas del frontend.
3. Con tres días consecutivos de prueba, quitar el día intermedio de ambos archivos. Verificar que se elimina la gestión ausente y permanece la cotización.
4. En una carpeta de pruebas de OneDrive, ejecutar la sincronización manual y confirmar los nombres seleccionados, ambos historiales y los resultados de consulta.

Queda por confirmar con el equipo quién autoriza los reprocesos, dónde consultar los registros del entorno productivo.
