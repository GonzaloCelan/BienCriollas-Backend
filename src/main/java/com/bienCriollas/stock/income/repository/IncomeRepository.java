package com.bienCriollas.stock.income.repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.bienCriollas.stock.income.dto.IncomeSummaryDTO;
import com.bienCriollas.stock.order.repository.DeliveredOrdersSql;
import com.bienCriollas.stock.income.dto.PedidosYaSettlementRequestDTO;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class IncomeRepository {

    private static final String PEDIDOS_YA_SETTLEMENT_SOURCE = "LIQUIDACION_PEDIDOS_YA";
    private static final ZoneId ARGENTINA_ZONE =
            ZoneId.of("America/Argentina/Buenos_Aires");

    private final JdbcTemplate jdbcTemplate;

    public BigDecimal sumPedidosYaSettlements(LocalDate start, LocalDate end) {
        String sql = """
            SELECT COALESCE(SUM(monto), 0)
            FROM liquidacion_pedidos_ya
            WHERE fecha >= ?
              AND fecha < ?
        """;

        return jdbcTemplate.queryForObject(sql, BigDecimal.class, start, end);
    }

    public record DailyIncome(IncomeSummaryDTO.IncomeByDayDTO amounts, int directOrders, int pedidosYaOrders) {}

    public List<DailyIncome> getIncomeByDay(LocalDate start, LocalDate end) {
        String sql = """
            SELECT
                p.fecha_comercial AS fecha,
                COUNT(CASE WHEN tipo_venta = 'PARTICULAR' THEN 1 END) AS particulares,
                COUNT(CASE WHEN tipo_venta = 'PEDIDOS_YA' THEN 1 END) AS pedidos_ya,
                COALESCE(SUM(CASE
                    WHEN tipo_venta = 'PARTICULAR' THEN monto_efectivo
                    ELSE 0
                END), 0) AS efectivo,
                COALESCE(SUM(CASE
                    WHEN tipo_venta = 'PARTICULAR' THEN monto_transferencia
                    ELSE 0
                END), 0) AS transferencia,
                COALESCE(SUM(CASE
                    WHEN tipo_venta = 'PEDIDOS_YA' THEN total_pedido
                    ELSE 0
                END), 0) AS pedidos_ya_estimado,
                COALESCE(SUM(CASE
                    WHEN tipo_venta = 'PARTICULAR' THEN monto_efectivo + monto_transferencia
                    WHEN tipo_venta = 'PEDIDOS_YA' THEN total_pedido
                    ELSE 0
                END), 0) AS total
            FROM %s
            GROUP BY p.fecha_comercial
            ORDER BY p.fecha_comercial
        """.formatted(DeliveredOrdersSql.inRange(
                "tipo_venta, monto_efectivo, monto_transferencia, total_pedido"));

        return jdbcTemplate.query(sql, (rs, rowNum) -> new DailyIncome(
                new IncomeSummaryDTO.IncomeByDayDTO(
                        rs.getDate("fecha").toLocalDate(),
                        rs.getBigDecimal("efectivo"),
                        rs.getBigDecimal("transferencia"),
                        rs.getBigDecimal("pedidos_ya_estimado"),
                        rs.getBigDecimal("total")),
                rs.getInt("particulares"), rs.getInt("pedidos_ya")),
                start, end, start, end);
    }

public List<IncomeSummaryDTO.IncomeMovementDTO> getMovements(
        LocalDate start,
        LocalDate end
) {
    String sql = """
        SELECT
            p.id_pedido AS id,
            p.id_pedido AS id_pedido,
            DATE(p.fecha_comercial) AS fecha,
            CAST(p.fecha_comercial AS DATETIME) AS fecha_hora,

            CONVERT(
                CASE
                    WHEN p.tipo_venta = 'PEDIDOS_YA'
                        THEN CONCAT('Order Ya #', p.id_pedido)
                    ELSE CONCAT('Order #', p.id_pedido, ' - ', p.nombre_cliente)
                END USING utf8mb4
            ) COLLATE utf8mb4_unicode_ci AS descripcion,

            CONVERT(p.tipo_venta USING utf8mb4) COLLATE utf8mb4_unicode_ci AS tipo_venta,

            CONVERT(
                CASE
                    WHEN p.tipo_venta = 'PEDIDOS_YA' THEN 'PEDIDOS_YA'
                    ELSE p.tipo_pago
                END USING utf8mb4
            ) COLLATE utf8mb4_unicode_ci AS medio_pago,

            CASE
                WHEN p.tipo_venta = 'PEDIDOS_YA' THEN p.total_pedido
                ELSE COALESCE(p.monto_efectivo, 0) + COALESCE(p.monto_transferencia, 0)
            END AS monto,

            CONVERT(
                CASE
                    WHEN p.tipo_venta = 'PEDIDOS_YA' THEN 'PENDIENTE_LIQUIDACION'
                    ELSE 'COBRADO'
                END USING utf8mb4
            ) COLLATE utf8mb4_unicode_ci AS estado_ingreso,

            CONVERT('PEDIDO' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS origen

        FROM %s

        UNION ALL

        SELECT
            l.id_liquidacion AS id,
            NULL AS id_pedido,
            l.fecha AS fecha,
            l.creado_en AS fecha_hora,

            CONVERT(
                COALESCE(l.descripcion, 'Liquidación Pedidos Ya') USING utf8mb4
            ) COLLATE utf8mb4_unicode_ci AS descripcion,

            CONVERT('PEDIDOS_YA' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS tipo_venta,

            CONVERT('LIQUIDACION' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS medio_pago,

            l.monto AS monto,

            CONVERT('LIQUIDACION_RECIBIDA' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS estado_ingreso,

            CONVERT('LIQUIDACION_PEDIDOS_YA' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS origen

        FROM liquidacion_pedidos_ya l
        WHERE l.fecha >= ?
          AND l.fecha < ?

        ORDER BY fecha_hora DESC, id DESC
    """.formatted(DeliveredOrdersSql.inRange(
            "id_pedido, nombre_cliente, tipo_venta, tipo_pago, total_pedido, monto_efectivo, monto_transferencia"));

    return jdbcTemplate.query(sql, (rs, rowNum) -> {
            String source = rs.getString("origen");
            LocalDateTime storedDateTime =
                    rs.getObject("fecha_hora", LocalDateTime.class);
            return new IncomeSummaryDTO.IncomeMovementDTO(
                    rs.getLong("id"),
                    rs.getObject("id_pedido") != null ? rs.getLong("id_pedido") : null,
                    rs.getDate("fecha").toLocalDate(),
                    convertToArgentinaDateTime(source, storedDateTime),
                    rs.getString("descripcion"),
                    rs.getString("tipo_venta"),
                    rs.getString("medio_pago"),
                    rs.getBigDecimal("monto"),
                    rs.getString("estado_ingreso"),
                    source
            );
        },
            start, end, start, end, start, end
    );
}

    public void registerPedidosYaSettlement(PedidosYaSettlementRequestDTO request) {
        String sql = """
            INSERT INTO liquidacion_pedidos_ya (fecha, monto, descripcion, creado_en)
            VALUES (?, ?, ?, ?)
        """;

        jdbcTemplate.update(
                sql,
                request.date(),
                request.amount(),
                request.description(),
                LocalDateTime.now(ZoneOffset.UTC)
        );
    }

    static LocalDateTime convertToArgentinaDateTime(
            String source,
            LocalDateTime storedDateTime) {
        if (storedDateTime == null
                || !PEDIDOS_YA_SETTLEMENT_SOURCE.equals(source)) {
            return storedDateTime;
        }
        return storedDateTime
                .atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(ARGENTINA_ZONE)
                .toLocalDateTime();
    }
}
