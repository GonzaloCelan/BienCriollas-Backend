package com.bienCriollas.stock.income.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.bienCriollas.stock.income.dto.IncomeSummaryDTO;
import com.bienCriollas.stock.income.service.IncomeService;

class IncomeRepositoryTest {

    private JdbcTemplate createDatabase() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:income-operational-date;MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa",
                "");
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.execute("DROP ALL OBJECTS");
        jdbcTemplate.execute("""
                CREATE TABLE pedido (
                    id_pedido BIGINT AUTO_INCREMENT PRIMARY KEY,
                    nombre_cliente VARCHAR(100),
                    tipo_venta VARCHAR(20) NOT NULL,
                    tipo_pago VARCHAR(20),
                    monto_efectivo DECIMAL(12,2) NOT NULL,
                    monto_transferencia DECIMAL(12,2) NOT NULL,
                    total_pedido DECIMAL(12,2) NOT NULL,
                    estado VARCHAR(20) NOT NULL,
                    fecha_pedido DATE,
                    fecha_entrega DATE
                )
                """);

        return jdbcTemplate;
    }

    @Test
    void attributesScheduledOrdersToTheirDeliveryDate() {
        var jdbcTemplate = createDatabase();
        LocalDate today = LocalDate.of(2026, 9, 13);
        insertDeliveredOrder(jdbcTemplate, new BigDecimal("100"), today, null);
        insertDeliveredOrder(jdbcTemplate, new BigDecimal("200"), today.minusDays(3), today);
        insertDeliveredOrder(jdbcTemplate, new BigDecimal("300"), today.minusDays(3), today.plusDays(1));
        insertDeliveredOrder(jdbcTemplate, new BigDecimal("400"), today.minusDays(1), null);

        IncomeRepository repository = new IncomeRepository(jdbcTemplate);
        var days = repository.getIncomeByDay(today, today.plusDays(1));
        assertEquals(1, days.size());
        var day = days.get(0);
        assertEquals(2, day.directOrders());
        assertEquals(0, day.pedidosYaOrders());
        assertEquals(today, day.amounts().date());
        assertEquals(0, new BigDecimal("300").compareTo(day.amounts().cash()));
        assertEquals(0, new BigDecimal("300").compareTo(day.amounts().total()));
    }

    @Test
    void monthlySummaryCountsBothChannelsButOnlyIncludesSettledMoneyInReceipts() {
        var jdbc = createDatabase();
        jdbc.execute("CREATE TABLE liquidacion_pedidos_ya (fecha DATE, monto DECIMAL(12,2))");
        jdbc.update("INSERT INTO liquidacion_pedidos_ya VALUES ('2026-09-03', 80), ('2026-10-01', 999)");
        jdbc.update("""
                INSERT INTO pedido (tipo_venta, monto_efectivo, monto_transferencia, total_pedido,
                                    estado, fecha_pedido, fecha_entrega) VALUES
                ('PARTICULAR', 10.15, 9.85, 20, 'ENTREGADO', '2026-09-01', '2026-09-01'),
                ('PARTICULAR', 0, 30, 30, 'ENTREGADO', '2026-09-02', NULL),
                ('PEDIDOS_YA', 0, 0, 100, 'ENTREGADO', '2026-08-31', '2026-09-02'),
                ('PARTICULAR', 500, 0, 500, 'CANCELADO', '2026-09-01', NULL),
                ('PEDIDOS_YA', 0, 0, 700, 'ENTREGADO', '2026-09-02', '2026-10-01')
                """);
        // H2 no admite CONVERT ... USING utf8mb4 del listado de movimientos.
        var service = new IncomeService(new IncomeRepository(jdbc) {
            @Override
            public List<IncomeSummaryDTO.IncomeMovementDTO> getMovements(LocalDate from, LocalDate to) {
                return List.of();
            }
        });
        var start = LocalDate.of(2026, 9, 1);
        var summary = service.getSummary(start, start.plusMonths(1));
        assertEquals(2, summary.directOrderCount());
        assertEquals(1, summary.pedidosYaOrderCount());
        assertEquals(2, summary.incomeByDay().size());
        assertEquals(0, new BigDecimal("10.15").compareTo(summary.cash()));
        assertEquals(0, new BigDecimal("39.85").compareTo(summary.transfer()));
        assertEquals(0, new BigDecimal("100").compareTo(summary.estimatedPedidosYa()));
        assertEquals(0, new BigDecimal("130").compareTo(summary.totalActuallyReceived()));
        assertEquals(summary.totalActuallyReceived(), summary.accumulatedPeriod());
        var empty = service.getSummary(start.minusMonths(1), start);
        assertEquals(0, empty.directOrderCount());
        assertEquals(0, empty.pedidosYaOrderCount());
        assertEquals(0, BigDecimal.ZERO.compareTo(empty.accumulatedPeriod()));
    }

    @Test
    void convertsUtcSettlementToArgentinaTime() {
        LocalDateTime storedUtc = LocalDateTime.of(2026, 8, 29, 2, 22);

        LocalDateTime argentinaTime = IncomeRepository.convertToArgentinaDateTime(
                "LIQUIDACION_PEDIDOS_YA",
                storedUtc);

        assertEquals(LocalDateTime.of(2026, 8, 28, 23, 22), argentinaTime);
    }

    @Test
    void doesNotConvertAnOrdersOperationalDate() {
        LocalDateTime orderDate = LocalDateTime.of(2026, 8, 29, 0, 0);

        LocalDateTime result = IncomeRepository.convertToArgentinaDateTime(
                "PEDIDO",
                orderDate);

        assertEquals(orderDate, result);
    }

    @Test
    void preservesNullDate() {
        assertNull(IncomeRepository.convertToArgentinaDateTime(
                "LIQUIDACION_PEDIDOS_YA",
                null));
    }

    private void insertDeliveredOrder(
            JdbcTemplate jdbcTemplate,
            BigDecimal amount,
            LocalDate creationDate,
            LocalDate deliveryDate) {
        jdbcTemplate.update("""
                INSERT INTO pedido (
                    nombre_cliente,
                    tipo_venta,
                    tipo_pago,
                    monto_efectivo,
                    monto_transferencia,
                    total_pedido,
                    estado,
                    fecha_pedido,
                    fecha_entrega
                ) VALUES (?, 'PARTICULAR', 'EFECTIVO', ?, 0, ?, 'ENTREGADO', ?, ?)
                """,
                "Cliente",
                amount,
                amount,
                creationDate,
                deliveryDate);
    }
}
