# CRM Backend — despliegue

API de actividades y cotizaciones, importación Excel y sincronización con Microsoft Graph. Gradle con Kotlin DSL, Java 25 LTS, Spring Boot 4.2.0 y Apache POI 6.0.0.

**[Guía de relevo del backend](docs/relevo.md)** · Operación diaria, columnas de Excel, actualización del histórico, API, diagnóstico y recuperación.

## Docker / Render

Usar el Dockerfile en la raíz del repositorio. Gradle 9.9.3 compila en una etapa separada; la imagen final contiene el JRE y la aplicación, con usuario 10001 sin privilegios. La versión de Gradle está fijada en la imagen de compilación; no requiere instalar Gradle en el servidor. No requiere archivos locales, volúmenes persistentes ni credenciales durante el build.

| Configuración | Valor |
| --- | --- |
| Puerto | Variable PORT; por defecto 8080 |
| Health check de Render | /actuator/health/readiness |
| Liveness | /actuator/health/liveness |
| Escritura | Solo /tmp; admite raíz de solo lectura con tmpfs /tmp, modo 1777 |
| Terminación | SIGTERM; permitir al menos 30 segundos para apagado ordenado |
| HTTPS | En el balanceador de la plataforma |
| Instancias | Una mientras se use el scheduler interno, para evitar sincronizaciones simultáneas |

Configurar las variables en el servicio, nunca en el repositorio:

| Variable | Uso |
| --- | --- |
| DB_URL | URL JDBC de PostgreSQL existente; configurar TLS según el proveedor |
| DB_USER / DB_PASS | Credenciales de la base |
| URL_FRONT | Origen HTTPS del frontend, o varios separados por coma, sin rutas |
| AZURE_CLIENT_ID / AZURE_CLIENT_SECRET / AZURE_TENANT_ID | Registro de aplicación de Microsoft Graph |
| ONEDRIVE_USER_ID / ONEDRIVE_FOLDER_PATH | Usuario y carpeta de los reportes |
| CRM_SYNC_CRON | Opcional; por defecto 08:00 de Colombia diariamente. El valor "-" pausa el horario automático |
| JAVA_TOOL_OPTIONS | Opcional; parámetros JVM administrados por la plataforma |

Las variables existentes mantienen sus nombres. La base debe tener el esquema del CRM: Hibernate valida las tablas al arrancar y no crea, modifica ni borra tablas en producción. Readiness incluye la disponibilidad de PostgreSQL; no expone detalles internos.

El frontend debe configurar CRM_API_URL con el origen público de este servicio. Se conservan las rutas /api/actividades, /api/cotizaciones, /api/excel/cargar y /api/onedrive/ejecutar. Las cargas admiten hasta 20 MB.

## Verificación antes de integrar

GitHub Actions construye las imágenes anterior y nueva, crea una base PostgreSQL efímera con el mapeo anterior y comprueba el arranque nuevo con validación del esquema. Verifica datos de actividades y cotizaciones, fechas JSON, CORS, health checks y ejecución sin privilegios con raíz de solo lectura. No usa datos ni secretos reales, no conecta con OneDrive y no despliega.

La validación del esquema generado no sustituye la comprobación de particularidades del esquema real administrado en producción.
