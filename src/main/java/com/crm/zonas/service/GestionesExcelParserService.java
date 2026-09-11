package com.crm.zonas.service;

import com.crm.zonas.dto.CargaResultadoDTO;
import com.crm.zonas.entity.*;
import com.crm.zonas.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class GestionesExcelParserService {

    private final ActividadRepository actividadRepo;
    private final EstadoRepository estadoRepo;
    private final TipoRepository tipoRepo;
    private final PropietarioRepository propietarioRepo;
    private final ClienteRepository clienteRepo;
    private final LugarRepository lugarRepo;
    private final CargaExcelRepository cargaRepo;

    private static final int COL_FECHA = 0;
    private static final int COL_DESCRIPCION = 1;
    private static final int COL_NOMBRE = 2;
    private static final int COL_PROPIETARIO = 3;
    private static final int COL_LUGAR = 4;
    private static final int COL_CLIENTE = 5;
    private static final int COL_ESTADO = 7;
    private static final int COL_TIPO = 8;
    private static final int BATCH_SIZE = 500;

    @Transactional
    public CargaResultadoDTO parsearYGuardar(ByteArrayInputStream stream,
                                             String nombreArchivo) throws IOException {
        return procesarStream(stream, nombreArchivo);
    }

    @Transactional
    public CargaResultadoDTO procesarExcel(MultipartFile file) throws IOException {
        return procesarStream(file.getInputStream(), file.getOriginalFilename());
    }

    /**
     * El reporte ges_ es un snapshot del periodo exportado, pero no trae un ID
     * estable de la actividad. Para sincronizarlo sin perder gestiones válidas:
     *
     * 1. Se identifica cada actividad por fecha + descripción + nombre +
     *    propietario + lugar + cliente.
     * 2. Estado y tipo se consideran datos actualizables.
     * 3. Los registros que siguen en el snapshot conservan su ID.
     * 4. Los nuevos se insertan y los que desaparecieron del mismo periodo se
     *    eliminan.
     *
     * Si cambia alguno de los campos usados como identidad, la fila se trata
     * correctamente como una sustitución (se inserta la nueva y se elimina la
     * anterior) dentro de la misma transacción.
     */
    private CargaResultadoDTO procesarStream(InputStream inputStream,
                                             String nombreArchivo) throws IOException {

        List<FilaGestion> filas = new ArrayList<>();
        List<String> logs = new ArrayList<>();
        Set<String> filasExactas = new HashSet<>();

        int invalidos = 0;
        int duplicadosExactos = 0;

        try (Workbook wb = new XSSFWorkbook(inputStream)) {
            Sheet sheet = wb.getSheetAt(0);
            DataFormatter fmt = new DataFormatter();
            FormulaEvaluator evaluator = wb.getCreationHelper().createFormulaEvaluator();

            for (int i = 1; i <= sheet.getLastRowNum(); i++) {
                Row row = sheet.getRow(i);
                if (row == null) continue;

                OffsetDateTime fecha = parseFecha(row.getCell(COL_FECHA), evaluator);
                String nombre = texto(row.getCell(COL_NOMBRE), fmt);
                String propietario = texto(row.getCell(COL_PROPIETARIO), fmt);

                if (fecha == null || nombre.isBlank() || propietario.isBlank()) {
                    invalidos++;
                    logs.add("Fila " + (i + 1)
                            + " inválida: fecha, nombre o propietario vacío");
                    continue;
                }

                FilaGestion fila = new FilaGestion(
                        fecha,
                        texto(row.getCell(COL_DESCRIPCION), fmt),
                        nombre,
                        propietario,
                        texto(row.getCell(COL_LUGAR), fmt),
                        texto(row.getCell(COL_CLIENTE), fmt),
                        texto(row.getCell(COL_ESTADO), fmt),
                        texto(row.getCell(COL_TIPO), fmt)
                );

                String huella = huellaCompleta(fila);
                if (!filasExactas.add(huella)) {
                    duplicadosExactos++;
                    logs.add("Fila " + (i + 1)
                            + " duplicada exacta dentro del archivo");
                    continue;
                }

                filas.add(fila);
            }
        }

        if (filas.isEmpty()) {
            return registrarResultado(
                    nombreArchivo,
                    0,
                    invalidos + duplicadosExactos,
                    logs,
                    "No se encontraron filas válidas; no se modificó la tabla actividades."
            );
        }

        OffsetDateTime fechaMin = filas.stream()
                .map(FilaGestion::fecha)
                .min(OffsetDateTime::compareTo)
                .orElseThrow();
        OffsetDateTime fechaMax = filas.stream()
                .map(FilaGestion::fecha)
                .max(OffsetDateTime::compareTo)
                .orElseThrow();

        OffsetDateTime desde = fechaMin.toLocalDate()
                .atStartOfDay()
                .atOffset(fechaMin.getOffset());
        OffsetDateTime hasta = fechaMax.toLocalDate()
                .plusDays(1)
                .atStartOfDay()
                .atOffset(fechaMax.getOffset());

        Map<String, Propietario> propietarios = cargarPorNombre(
                propietarioRepo.findAll(), Propietario::getNombre);
        Map<String, Estado> estados = cargarPorNombre(
                estadoRepo.findAll(), Estado::getNombre);
        Map<String, Tipo> tipos = cargarPorNombre(
                tipoRepo.findAll(), Tipo::getNombre);
        Map<String, Cliente> clientes = cargarPorNombre(
                clienteRepo.findAll(), Cliente::getNombre);
        Map<String, Lugar> lugares = cargarPorNombre(
                lugarRepo.findAll(), Lugar::getNombre);

        List<Actividad> actuales = actividadRepo.findPeriodoWithRelations(desde, hasta);
        Map<String, Deque<Actividad>> actualesPorClave = new HashMap<>();

        for (Actividad actual : actuales) {
            actualesPorClave
                    .computeIfAbsent(claveIdentidad(actual), k -> new ArrayDeque<>())
                    .addLast(actual);
        }

        List<Actividad> porGuardar = new ArrayList<>(BATCH_SIZE);
        int insertados = 0;
        int actualizados = 0;
        int sinCambios = 0;

        for (FilaGestion fila : filas) {
            Propietario propietario = resolverPropietario(
                    fila.propietario(), propietarios);
            Estado estado = resolverEstado(fila.estado(), estados);
            Tipo tipo = resolverTipo(fila.tipo(), tipos);
            Cliente cliente = resolverCliente(fila.cliente(), clientes);
            Lugar lugar = resolverLugar(fila.lugar(), lugares);

            Actividad datosExcel = Actividad.builder()
                    .fechaCreacion(fila.fecha())
                    .nombre(fila.nombre())
                    .descripcion(fila.descripcion())
                    .estado(estado)
                    .tipo(tipo)
                    .propietario(propietario)
                    .cliente(cliente)
                    .lugar(lugar)
                    .build();

            Deque<Actividad> candidatos = actualesPorClave.get(claveIdentidad(fila));
            Actividad existente = candidatos == null || candidatos.isEmpty()
                    ? null
                    : candidatos.removeFirst();

            if (existente == null) {
                porGuardar.add(datosExcel);
                insertados++;
            } else if (tieneCambiosActualizables(existente, datosExcel)) {
                copiarDatos(datosExcel, existente);
                porGuardar.add(existente);
                actualizados++;
            } else {
                sinCambios++;
            }

            if (porGuardar.size() >= BATCH_SIZE) {
                actividadRepo.saveAll(porGuardar);
                actividadRepo.flush();
                porGuardar.clear();
            }
        }

        List<Integer> idsAEliminar = actualesPorClave.values().stream()
                .flatMap(Collection::stream)
                .map(Actividad::getId)
                .filter(Objects::nonNull)
                .toList();

        if (!idsAEliminar.isEmpty()) {
            actividadRepo.deleteAllByIdInBatch(idsAEliminar);
            actividadRepo.flush();
        }

        if (!porGuardar.isEmpty()) {
            actividadRepo.saveAll(porGuardar);
            actividadRepo.flush();
        }

        int eliminados = idsAEliminar.size();
        String resumen = "Sincronización de gestiones "
                + desde.toLocalDate() + " a " + hasta.minusDays(1).toLocalDate()
                + ": " + insertados + " nuevas, "
                + actualizados + " actualizadas, "
                + sinCambios + " sin cambios, "
                + eliminados + " retiradas del snapshot, "
                + duplicadosExactos + " duplicados exactos omitidos y "
                + invalidos + " filas inválidas.";

        log.info(resumen);

        return registrarResultado(
                nombreArchivo,
                insertados + actualizados,
                invalidos + duplicadosExactos,
                logs,
                resumen
        );
    }

    private boolean tieneCambiosActualizables(Actividad actual, Actividad nuevo) {
        return !Objects.equals(normalizar(actual.getNombre()), normalizar(nuevo.getNombre()))
                || !Objects.equals(normalizar(actual.getDescripcion()), normalizar(nuevo.getDescripcion()))
                || !mismoId(actual.getEstado(), nuevo.getEstado())
                || !mismoId(actual.getTipo(), nuevo.getTipo())
                || !mismoId(actual.getPropietario(), nuevo.getPropietario())
                || !mismoId(actual.getCliente(), nuevo.getCliente())
                || !mismoId(actual.getLugar(), nuevo.getLugar());
    }

    private void copiarDatos(Actividad origen, Actividad destino) {
        destino.setFechaCreacion(origen.getFechaCreacion());
        destino.setNombre(origen.getNombre());
        destino.setDescripcion(origen.getDescripcion());
        destino.setEstado(origen.getEstado());
        destino.setTipo(origen.getTipo());
        destino.setPropietario(origen.getPropietario());
        destino.setCliente(origen.getCliente());
        destino.setLugar(origen.getLugar());
    }

    private boolean mismoId(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;

        if (a instanceof Estado x && b instanceof Estado y)
            return Objects.equals(x.getId(), y.getId());
        if (a instanceof Tipo x && b instanceof Tipo y)
            return Objects.equals(x.getId(), y.getId());
        if (a instanceof Propietario x && b instanceof Propietario y)
            return Objects.equals(x.getId(), y.getId());
        if (a instanceof Cliente x && b instanceof Cliente y)
            return Objects.equals(x.getId(), y.getId());
        if (a instanceof Lugar x && b instanceof Lugar y)
            return Objects.equals(x.getId(), y.getId());

        return Objects.equals(a, b);
    }

    private CargaResultadoDTO registrarResultado(String nombreArchivo,
                                                 int cargados,
                                                 int omitidos,
                                                 List<String> logs,
                                                 String resumen) {
        List<String> notas = new ArrayList<>();
        notas.add(resumen);
        notas.addAll(logs);

        CargaExcel registro = CargaExcel.builder()
                .nombreArchivo(nombreArchivo)
                .registrosCargados(cargados)
                .registrosOmitidos(omitidos)
                .notas(String.join(" | ", notas))
                .build();

        cargaRepo.save(registro);

        return new CargaResultadoDTO(
                nombreArchivo,
                cargados,
                omitidos,
                registro.getFechaCarga(),
                registro.getNotas()
        );
    }

    private record FilaGestion(
            OffsetDateTime fecha,
            String descripcion,
            String nombre,
            String propietario,
            String lugar,
            String cliente,
            String estado,
            String tipo
    ) {}

    private String huellaCompleta(FilaGestion f) {
        return claveIdentidad(f)
                + "|" + normalizar(f.estado())
                + "|" + normalizar(f.tipo());
    }

    private String claveIdentidad(FilaGestion f) {
        return f.fecha() + "|"
                + normalizar(f.descripcion()) + "|"
                + normalizar(f.nombre()) + "|"
                + normalizar(f.propietario()) + "|"
                + normalizar(f.lugar()) + "|"
                + normalizar(f.cliente());
    }

    private String claveIdentidad(Actividad a) {
        return a.getFechaCreacion() + "|"
                + normalizar(a.getDescripcion()) + "|"
                + normalizar(a.getNombre()) + "|"
                + normalizar(a.getPropietario() == null ? null : a.getPropietario().getNombre()) + "|"
                + normalizar(a.getLugar() == null ? null : a.getLugar().getNombre()) + "|"
                + normalizar(a.getCliente() == null ? null : a.getCliente().getNombre());
    }

    private String texto(Cell cell, DataFormatter fmt) {
        if (cell == null) return "";
        return fmt.formatCellValue(cell)
                .replace("\u00A0", " ")
                .trim()
                .replaceAll("\\s+", " ");
    }

    private OffsetDateTime parseFecha(Cell cell, FormulaEvaluator ev) {
        if (cell == null) return null;

        try {
            CellType type = cell.getCellType() == CellType.FORMULA
                    ? ev.evaluateFormulaCell(cell)
                    : cell.getCellType();

            if (type == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().atOffset(ZoneOffset.UTC);
            }

            if (type == CellType.STRING) {
                String s = cell.getStringCellValue().trim().replaceAll("\\s+", " ");
                for (String pattern : List.of(
                        "dd/MM/yyyy HH:mm", "dd/MM/yyyy H:mm",
                        "yyyy-MM-dd HH:mm", "yyyy-MM-dd H:mm",
                        "yyyy-MM-dd", "dd/MM/yyyy")) {
                    DateTimeFormatter dtf = DateTimeFormatter.ofPattern(pattern);
                    try {
                        return LocalDateTime.parse(s, dtf).atOffset(ZoneOffset.UTC);
                    } catch (Exception ignored) {
                        try {
                            return LocalDate.parse(s, dtf)
                                    .atStartOfDay()
                                    .atOffset(ZoneOffset.UTC);
                        } catch (Exception ignoredAgain) {
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }

        return null;
    }

    private <T> Map<String, T> cargarPorNombre(List<T> entidades,
                                               Function<T, String> extractor) {
        return entidades.stream()
                .filter(Objects::nonNull)
                .filter(e -> extractor.apply(e) != null && !extractor.apply(e).isBlank())
                .collect(Collectors.toMap(
                        e -> normalizar(extractor.apply(e)),
                        Function.identity(),
                        (existente, ignorado) -> existente,
                        HashMap::new
                ));
    }

    private Propietario resolverPropietario(String nombre,
                                            Map<String, Propietario> cache) {
        String key = normalizar(nombre);
        Propietario existente = cache.get(key);
        if (existente != null) return existente;

        Propietario nuevo = propietarioRepo.save(
                Propietario.builder().nombre(nombre.trim().toUpperCase()).build());
        cache.put(key, nuevo);
        return nuevo;
    }

    private Estado resolverEstado(String nombre, Map<String, Estado> cache) {
        if (nombre.isBlank()) return null;
        return cache.computeIfAbsent(normalizar(nombre), key ->
                estadoRepo.save(Estado.builder().nombre(nombre.trim()).build()));
    }

    private Tipo resolverTipo(String nombre, Map<String, Tipo> cache) {
        if (nombre.isBlank()) return null;
        return cache.computeIfAbsent(normalizar(nombre), key ->
                tipoRepo.save(Tipo.builder().nombre(nombre.trim()).build()));
    }

    private Cliente resolverCliente(String nombre, Map<String, Cliente> cache) {
        if (nombre.isBlank()) return null;
        return cache.computeIfAbsent(normalizar(nombre), key ->
                clienteRepo.save(Cliente.builder().nombre(nombre.trim()).build()));
    }

    private Lugar resolverLugar(String nombre, Map<String, Lugar> cache) {
        if (nombre.isBlank()) return null;
        return cache.computeIfAbsent(normalizar(nombre), key ->
                lugarRepo.save(Lugar.builder().nombre(nombre.trim()).build()));
    }

    private String normalizar(String valor) {
        return valor == null
                ? ""
                : valor.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
