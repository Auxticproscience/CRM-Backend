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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class CotizacionesParserService {

    private final CotizacionRepository    cotizacionRepo;
    private final PropietarioRepository   propietarioRepo;
    private final ClienteRepository       clienteRepo;
    private final TipoClienteRepository   tipoClienteRepo;
    private final CentroOperacionRepository centroOperacionRepo;
    private final ListaPrecioRepository   listaPrecioRepo;
    private final CondicionPagoRepository condicionPagoRepo;
    private final CargaExcelRepository    cargaRepo;

    private static final int COL_FECHA_CREACION       = 0;
    private static final int COL_NOTAS_PEDIDO         = 1;
    private static final int COL_NUMERO_COTIZACION    = 2;
    private static final int COL_PROPIETARIO          = 3;
    private static final int COL_CREADO_POR           = 4;
    private static final int COL_VALOR_TOTAL          = 5;
    private static final int COL_TIPO_CLIENTE         = 6;
    private static final int COL_FACTURAR_A           = 7;
    private static final int COL_CENTRO_OPERACION     = 8;
    private static final int COL_FECHA_ENTREGA        = 9;
    private static final int COL_LISTA_PRECIOS        = 10;
    private static final int COL_PUNTO_ENVIO          = 11;
    private static final int COL_VALOR_SUBTOTAL       = 12;
    private static final int COL_VALOR_BRUTO          = 13;
    private static final int COL_IMPUESTOS            = 14;
    private static final int COL_DESCUENTOS           = 15;
    private static final int COL_CONDICION_PAGO       = 16;
    private static final int COL_PEDIDO_ERP           = 17;
    private static final int COL_ROWID_ERP            = 18;
    private static final int COL_VENDEDOR             = 19;
    private static final int COL_DESCUENTO_GLOBAL_PCT = 20;
    private static final int COL_VALOR_DESC_GLOBAL    = 21;
    private static final int BATCH_SIZE = 500;


    @Transactional
    public CargaResultadoDTO parsearYGuardar(ByteArrayInputStream stream,
                                             String nombreArchivo) throws IOException {
        return procesarStream(stream, nombreArchivo);
    }


    @Transactional
    public CargaResultadoDTO procesarExcel(InputStream inputStream,
                                           String nombreArchivo) throws IOException {
        return procesarStream(inputStream, nombreArchivo);
    }

    private CargaResultadoDTO procesarStream(InputStream inputStream,
                                             String nombreArchivo) throws IOException {
        int insertados = 0;
        int actualizados = 0;
        int sinCambios = 0;
        int omitidos = 0;
        List<String> errores = new ArrayList<>();

        List<Cotizacion> lote = new ArrayList<>(BATCH_SIZE);
        Set<String> cotizacionesProcesadas = new HashSet<>();

        try (Workbook wb = new XSSFWorkbook(inputStream)) {
            Sheet sheet = wb.getSheetAt(0);
            DataFormatter fmt = new DataFormatter();
            FormulaEvaluator evaluator = wb.getCreationHelper().createFormulaEvaluator();

            Map<String, Propietario> propietarios = cargarPorNombre(
                    propietarioRepo.findAll(), Propietario::getNombre);
            Map<String, Cliente> clientes = cargarPorNombre(
                    clienteRepo.findAll(), Cliente::getNombre);
            Map<String, TipoCliente> tiposCliente = cargarPorNombre(
                    tipoClienteRepo.findAll(), TipoCliente::getNombre);
            Map<String, CentroOperacion> centrosOperacion = cargarPorNombre(
                    centroOperacionRepo.findAll(), CentroOperacion::getNombre);
            Map<String, ListaPrecio> listasPrecio = cargarPorNombre(
                    listaPrecioRepo.findAll(), ListaPrecio::getNombre);
            Map<String, CondicionPago> condicionesPago = cargarPorNombre(
                    condicionPagoRepo.findAll(), CondicionPago::getNombre);

            // COT-xxxxx sí es una llave estable en el Excel, por eso aquí hacemos
            // UPSERT real: insertar si no existe y actualizar si cambió.
            Map<String, Cotizacion> existentes = cotizacionRepo.findAll().stream()
                    .filter(c -> c.getNumeroCotizacion() != null
                            && !c.getNumeroCotizacion().isBlank())
                    .collect(Collectors.toMap(
                            c -> normalizar(c.getNumeroCotizacion()),
                            Function.identity(),
                            (primera, ignorada) -> primera,
                            HashMap::new
                    ));

            for (int i = 1; i <= sheet.getLastRowNum(); i++) {
                Row row = sheet.getRow(i);
                if (row == null) continue;

                try {
                    String numeroCot = texto(row.getCell(COL_NUMERO_COTIZACION), fmt);
                    String propNombre = texto(row.getCell(COL_PROPIETARIO), fmt);
                    String creadoPorNombre = texto(row.getCell(COL_CREADO_POR), fmt);
                    OffsetDateTime fechaCreacion = parseFechaHora(
                            row.getCell(COL_FECHA_CREACION), evaluator);
                    BigDecimal valorTotal = parseDecimal(
                            row.getCell(COL_VALOR_TOTAL), fmt);

                    if (numeroCot.isBlank() || propNombre.isBlank()
                            || creadoPorNombre.isBlank() || fechaCreacion == null
                            || valorTotal == null) {
                        omitidos++;
                        errores.add("Fila " + (i + 1) + ": campos obligatorios vacíos");
                        continue;
                    }

                    String numeroNormalizado = normalizar(numeroCot);
                    if (!cotizacionesProcesadas.add(numeroNormalizado)) {
                        omitidos++;
                        errores.add("Fila " + (i + 1)
                                + ": cotización duplicada dentro del archivo");
                        continue;
                    }

                    Propietario propietario = resolverPropietario(propNombre, propietarios);
                    Propietario creadoPor = resolverPropietario(creadoPorNombre, propietarios);
                    Propietario vendedor = resolverPropietarioOpcional(
                            texto(row.getCell(COL_VENDEDOR), fmt), propietarios);
                    Cliente cliente = resolverCliente(
                            texto(row.getCell(COL_FACTURAR_A), fmt), clientes);
                    TipoCliente tipoCliente = resolverTipoCliente(
                            texto(row.getCell(COL_TIPO_CLIENTE), fmt), tiposCliente);
                    CentroOperacion centroOp = resolverCentroOperacion(
                            texto(row.getCell(COL_CENTRO_OPERACION), fmt), centrosOperacion);
                    ListaPrecio listaPrecio = resolverListaPrecio(
                            texto(row.getCell(COL_LISTA_PRECIOS), fmt), listasPrecio);
                    CondicionPago condicionPago = resolverCondicionPago(
                            texto(row.getCell(COL_CONDICION_PAGO), fmt), condicionesPago);

                    String pedidoErpTexto = texto(row.getCell(COL_PEDIDO_ERP), fmt);
                    String pedidoErp = pedidoErpTexto.isBlank() ? null : pedidoErpTexto;

                    Cotizacion datosExcel = Cotizacion.builder()
                            .fechaCreacion(fechaCreacion)
                            .numeroCotizacion(numeroCot)
                            .propietario(propietario)
                            .creadoPor(creadoPor)
                            .vendedor(vendedor)
                            .cliente(cliente)
                            .puntoEnvio(texto(row.getCell(COL_PUNTO_ENVIO), fmt))
                            .tipoCliente(tipoCliente)
                            .centroOperacion(centroOp)
                            .listaPrecio(listaPrecio)
                            .condicionPago(condicionPago)
                            .fechaEntrega(parseFechaSolo(
                                    row.getCell(COL_FECHA_ENTREGA), evaluator))
                            .valorBruto(parseDecimal(row.getCell(COL_VALOR_BRUTO), fmt))
                            .valorSubtotal(parseDecimal(row.getCell(COL_VALOR_SUBTOTAL), fmt))
                            .impuestos(parseDecimal(row.getCell(COL_IMPUESTOS), fmt))
                            .descuentos(parseDecimal(row.getCell(COL_DESCUENTOS), fmt))
                            .descuentoGlobalPct(parseDecimal(
                                    row.getCell(COL_DESCUENTO_GLOBAL_PCT), fmt))
                            .valorDescuentoGlobal(parseDecimal(
                                    row.getCell(COL_VALOR_DESC_GLOBAL), fmt))
                            .valorTotal(valorTotal)
                            .pedidoErp(pedidoErp)
                            .rowidErp(parseDecimal(row.getCell(COL_ROWID_ERP), fmt))
                            .notasPedido(texto(row.getCell(COL_NOTAS_PEDIDO), fmt))
                            .build();

                    Cotizacion existente = existentes.get(numeroNormalizado);

                    if (existente == null) {
                        lote.add(datosExcel);
                        existentes.put(numeroNormalizado, datosExcel);
                        insertados++;
                    } else if (tieneCambios(existente, datosExcel)) {
                        copiarDatos(datosExcel, existente);
                        lote.add(existente);
                        actualizados++;
                    } else {
                        sinCambios++;
                    }

                    if (lote.size() >= BATCH_SIZE) {
                        cotizacionRepo.saveAll(lote);
                        cotizacionRepo.flush();
                        lote.clear();
                    }

                } catch (Exception e) {
                    log.warn("Fila {} omitida: {}", i + 1, e.getMessage());
                    errores.add("Fila " + (i + 1) + ": " + e.getMessage());
                    omitidos++;
                }
            }
        }

        if (!lote.isEmpty()) {
            cotizacionRepo.saveAll(lote);
            cotizacionRepo.flush();
        }

        String resumen = "Sincronización de cotizaciones: "
                + insertados + " nuevas, "
                + actualizados + " actualizadas, "
                + sinCambios + " sin cambios, "
                + omitidos + " omitidas.";

        if (!errores.isEmpty()) {
            resumen += " Detalle: " + String.join(" | ", errores);
        }

        CargaExcel registro = CargaExcel.builder()
                .nombreArchivo(nombreArchivo)
                .registrosCargados(insertados + actualizados)
                .registrosOmitidos(omitidos)
                .notas(resumen)
                .build();
        cargaRepo.save(registro);

        log.info(resumen);

        return new CargaResultadoDTO(
                nombreArchivo,
                insertados + actualizados,
                omitidos,
                registro.getFechaCarga(),
                registro.getNotas()
        );
    }

    private boolean tieneCambios(Cotizacion actual, Cotizacion nuevo) {
        return !Objects.equals(actual.getFechaCreacion(), nuevo.getFechaCreacion())
                || !mismoId(actual.getPropietario(), nuevo.getPropietario())
                || !mismoId(actual.getCreadoPor(), nuevo.getCreadoPor())
                || !mismoId(actual.getVendedor(), nuevo.getVendedor())
                || !mismoId(actual.getCliente(), nuevo.getCliente())
                || !Objects.equals(normalizarNullable(actual.getPuntoEnvio()),
                normalizarNullable(nuevo.getPuntoEnvio()))
                || !mismoId(actual.getTipoCliente(), nuevo.getTipoCliente())
                || !mismoId(actual.getCentroOperacion(), nuevo.getCentroOperacion())
                || !mismoId(actual.getListaPrecio(), nuevo.getListaPrecio())
                || !mismoId(actual.getCondicionPago(), nuevo.getCondicionPago())
                || !Objects.equals(actual.getFechaEntrega(), nuevo.getFechaEntrega())
                || !mismoDecimal(actual.getValorBruto(), nuevo.getValorBruto())
                || !mismoDecimal(actual.getValorSubtotal(), nuevo.getValorSubtotal())
                || !mismoDecimal(actual.getImpuestos(), nuevo.getImpuestos())
                || !mismoDecimal(actual.getDescuentos(), nuevo.getDescuentos())
                || !mismoDecimal(actual.getDescuentoGlobalPct(), nuevo.getDescuentoGlobalPct())
                || !mismoDecimal(actual.getValorDescuentoGlobal(), nuevo.getValorDescuentoGlobal())
                || !mismoDecimal(actual.getValorTotal(), nuevo.getValorTotal())
                || !Objects.equals(normalizarNullable(actual.getPedidoErp()),
                normalizarNullable(nuevo.getPedidoErp()))
                || !mismoDecimal(actual.getRowidErp(), nuevo.getRowidErp())
                || !Objects.equals(normalizarNullable(actual.getNotasPedido()),
                normalizarNullable(nuevo.getNotasPedido()));
    }

    private void copiarDatos(Cotizacion origen, Cotizacion destino) {
        destino.setFechaCreacion(origen.getFechaCreacion());
        destino.setPropietario(origen.getPropietario());
        destino.setCreadoPor(origen.getCreadoPor());
        destino.setVendedor(origen.getVendedor());
        destino.setCliente(origen.getCliente());
        destino.setPuntoEnvio(origen.getPuntoEnvio());
        destino.setTipoCliente(origen.getTipoCliente());
        destino.setCentroOperacion(origen.getCentroOperacion());
        destino.setListaPrecio(origen.getListaPrecio());
        destino.setCondicionPago(origen.getCondicionPago());
        destino.setFechaEntrega(origen.getFechaEntrega());
        destino.setValorBruto(origen.getValorBruto());
        destino.setValorSubtotal(origen.getValorSubtotal());
        destino.setImpuestos(origen.getImpuestos());
        destino.setDescuentos(origen.getDescuentos());
        destino.setDescuentoGlobalPct(origen.getDescuentoGlobalPct());
        destino.setValorDescuentoGlobal(origen.getValorDescuentoGlobal());
        destino.setValorTotal(origen.getValorTotal());
        destino.setPedidoErp(origen.getPedidoErp());
        destino.setRowidErp(origen.getRowidErp());
        destino.setNotasPedido(origen.getNotasPedido());
    }

    private boolean mismoId(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;

        if (a instanceof Propietario x && b instanceof Propietario y)
            return Objects.equals(x.getId(), y.getId());
        if (a instanceof Cliente x && b instanceof Cliente y)
            return Objects.equals(x.getId(), y.getId());
        if (a instanceof TipoCliente x && b instanceof TipoCliente y)
            return Objects.equals(x.getId(), y.getId());
        if (a instanceof CentroOperacion x && b instanceof CentroOperacion y)
            return Objects.equals(x.getId(), y.getId());
        if (a instanceof ListaPrecio x && b instanceof ListaPrecio y)
            return Objects.equals(x.getId(), y.getId());
        if (a instanceof CondicionPago x && b instanceof CondicionPago y)
            return Objects.equals(x.getId(), y.getId());

        return Objects.equals(a, b);
    }

    private boolean mismoDecimal(BigDecimal a, BigDecimal b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.compareTo(b) == 0;
    }

    private String normalizarNullable(String valor) {
        return valor == null ? "" : valor.trim().replaceAll("\\s+", " ");
    }

    private <T> Map<String, T> cargarPorNombre(List<T> entidades, Function<T, String> extractor) {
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

    private Propietario resolverPropietario(String nombre, Map<String, Propietario> cache) {
        String key = normalizar(nombre);
        Propietario existente = cache.get(key);
        if (existente != null) return existente;

        Propietario nuevo = propietarioRepo.save(
                Propietario.builder().nombre(nombre.trim().toUpperCase()).build());
        cache.put(key, nuevo);
        return nuevo;
    }

    private Propietario resolverPropietarioOpcional(String nombre, Map<String, Propietario> cache) {
        if (nombre.isBlank()) return null;
        return resolverPropietario(nombre, cache);
    }

    private Cliente resolverCliente(String nombre, Map<String, Cliente> cache) {
        if (nombre.isBlank()) return null;
        return cache.computeIfAbsent(normalizar(nombre), key ->
                clienteRepo.save(Cliente.builder().nombre(nombre.trim()).build()));
    }

    private TipoCliente resolverTipoCliente(String nombre, Map<String, TipoCliente> cache) {
        if (nombre.isBlank()) return null;
        return cache.computeIfAbsent(normalizar(nombre), key ->
                tipoClienteRepo.save(TipoCliente.builder().nombre(nombre.trim().toUpperCase()).build()));
    }

    private CentroOperacion resolverCentroOperacion(String nombre, Map<String, CentroOperacion> cache) {
        if (nombre.isBlank()) return null;
        return cache.computeIfAbsent(normalizar(nombre), key ->
                centroOperacionRepo.save(CentroOperacion.builder().nombre(nombre.trim().toUpperCase()).build()));
    }

    private ListaPrecio resolverListaPrecio(String nombre, Map<String, ListaPrecio> cache) {
        if (nombre.isBlank()) return null;
        return cache.computeIfAbsent(normalizar(nombre), key ->
                listaPrecioRepo.save(ListaPrecio.builder().nombre(nombre.trim().toUpperCase()).build()));
    }

    private CondicionPago resolverCondicionPago(String nombre, Map<String, CondicionPago> cache) {
        if (nombre.isBlank()) return null;
        return cache.computeIfAbsent(normalizar(nombre), key ->
                condicionPagoRepo.save(CondicionPago.builder().nombre(nombre.trim().toUpperCase()).build()));
    }

    private String normalizar(String valor) {
        return valor == null ? "" : valor.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private String texto(Cell cell, DataFormatter fmt) {
        if (cell == null) return "";

        return fmt.formatCellValue(cell)
                .replace("\u00A0", " ")
                .trim()
                .replaceAll("\\s+", " ");
    }

    private OffsetDateTime parseFechaHora(Cell cell, FormulaEvaluator ev) {
        if (cell == null) return null;

        CellType type = cell.getCellType() == CellType.FORMULA
                ? ev.evaluateFormulaCell(cell) : cell.getCellType();

        if (type == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
            return cell.getLocalDateTimeCellValue().atOffset(ZoneOffset.UTC);
        }

        if (type == CellType.STRING) {
            String s = cell.getStringCellValue().trim().replaceAll("\\s+", " ");
            for (String pattern : List.of(
                    "dd/MM/yyyy HH:mm", "dd/MM/yyyy H:mm",
                    "yyyy-MM-dd HH:mm", "yyyy-MM-dd H:mm",
                    "yyyy-MM-dd", "dd/MM/yyyy")) {
                try {
                    DateTimeFormatter dtf = DateTimeFormatter.ofPattern(pattern);
                    try {
                        return LocalDateTime.parse(s, dtf).atOffset(ZoneOffset.UTC);
                    } catch (Exception ignored) {
                        return LocalDate.parse(s, dtf).atStartOfDay().atOffset(ZoneOffset.UTC);
                    }
                } catch (Exception ignored) {}
            }
        }
        return null;
    }

    private LocalDate parseFechaSolo(Cell cell, FormulaEvaluator ev) {
        if (cell == null) return null;

        CellType type = cell.getCellType() == CellType.FORMULA
                ? ev.evaluateFormulaCell(cell) : cell.getCellType();

        if (type == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
            return cell.getLocalDateTimeCellValue().toLocalDate();
        }

        if (type == CellType.STRING) {
            String s = cell.getStringCellValue().trim();
            for (String pattern : List.of(
                    "yyyy-MM-dd", "dd/MM/yyyy", "MM/dd/yyyy", "dd-MM-yyyy")) {
                try {
                    return LocalDate.parse(s, DateTimeFormatter.ofPattern(pattern));
                } catch (Exception ignored) {}
            }
        }
        return null;
    }

    private BigDecimal parseDecimal(Cell cell, DataFormatter fmt) {
        if (cell == null) return null;

        if (cell.getCellType() == CellType.NUMERIC) {
            return BigDecimal.valueOf(cell.getNumericCellValue());
        }

        String s = fmt.formatCellValue(cell).trim().replace(",", "");
        if (s.isBlank()) return null;

        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            log.warn("No se pudo parsear valor decimal: '{}'", s);
            return null;
        }
    }
}