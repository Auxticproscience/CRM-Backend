package com.crm.zonas.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class SchedulerService {

    private static final Logger log = LoggerFactory.getLogger(SchedulerService.class);

    private final OneDriveService oneDriveService;
    private final GestionesExcelParserService gestionesParser;
    private final CotizacionesParserService cotizacionesParser;

    public SchedulerService(OneDriveService oneDriveService,
                            GestionesExcelParserService gestionesParser,
                            CotizacionesParserService cotizacionesParser) {
        this.oneDriveService = oneDriveService;
        this.gestionesParser = gestionesParser;
        this.cotizacionesParser = cotizacionesParser;
    }

    /**
     * Todos los días a las 8:00 AM de Colombia busca los reportes en OneDrive.
     * Si en la carpeta hay archivos de varios días, procesa SOLO el más reciente
     * de cada prefijo para no volver a aplicar snapshots antiguos.
     */
    @Scheduled(cron = "${crm.sync.cron}", zone = "America/Bogota")
    public void procesarArchivosDelDia() {
        log.info("=== Scheduler iniciado: buscando archivos en OneDrive ===");

        try {
            String token = oneDriveService.obtenerToken();
            List<OneDriveService.ArchivoOneDrive> archivos =
                    oneDriveService.listarArchivosXlsx(token);

            if (archivos.isEmpty()) {
                log.info("No se encontraron archivos .xlsx en la carpeta de OneDrive.");
                return;
            }

            Map<String, OneDriveService.ArchivoOneDrive> ultimoPorTipo = new LinkedHashMap<>();

            // OneDriveService ya devuelve la lista desde el más reciente.
            for (OneDriveService.ArchivoOneDrive archivo : archivos) {
                String tipo = tipoArchivo(archivo.nombre());
                if (tipo != null) {
                    ultimoPorTipo.putIfAbsent(tipo, archivo);
                }
            }

            for (OneDriveService.ArchivoOneDrive archivo : ultimoPorTipo.values()) {
                procesarArchivo(token, archivo);
            }

            log.info("=== Scheduler finalizado: {} snapshot(s) procesado(s) ===",
                    ultimoPorTipo.size());

        } catch (Exception e) {
            log.error("Error en el scheduler: {}", e.getMessage(), e);
        }
    }

    public void ejecutarManualmente() {
        procesarArchivosDelDia();
    }

    private String tipoArchivo(String nombreArchivo) {
        String nombre = nombreArchivo == null
                ? ""
                : nombreArchivo.toLowerCase().trim();

        if (nombre.startsWith("ges_")) return "ges";
        if (nombre.startsWith("cot_")) return "cot";
        if (nombre.startsWith("ped_")) return "ped";
        return null;
    }

    private void procesarArchivo(String token,
                                 OneDriveService.ArchivoOneDrive archivo) {
        String nombre = archivo.nombre().toLowerCase().trim();
        log.info("Procesando snapshot: {} (modificado: {})",
                archivo.nombre(), archivo.ultimaModificacion());

        try {
            byte[] contenido = oneDriveService.descargarArchivo(token, archivo.id());
            ByteArrayInputStream stream = new ByteArrayInputStream(contenido);

            if (nombre.startsWith("ges_")) {
                gestionesParser.parsearYGuardar(stream, archivo.nombre());
                log.info("  -> GestionesParser OK");

            } else if (nombre.startsWith("cot_")) {
                cotizacionesParser.parsearYGuardar(stream, archivo.nombre());
                log.info("  -> CotizacionesParser OK");

            } else if (nombre.startsWith("ped_")) {
                log.warn("  -> PedidosParser pendiente, archivo ignorado: {}",
                        archivo.nombre());
            }

        } catch (Exception e) {
            log.error("  -> Error procesando '{}': {}",
                    archivo.nombre(), e.getMessage(), e);
        }
    }
}
