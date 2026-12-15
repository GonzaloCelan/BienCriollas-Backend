package com.bienCriollas.stock.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import com.bienCriollas.stock.order.dto.ScheduledOrderSummaryDTO;
import com.bienCriollas.stock.order.entity.Order;
import com.bienCriollas.stock.order.entity.OrderDetail;
import com.bienCriollas.stock.order.enums.OrderStatus;
import com.bienCriollas.stock.order.enums.PaymentType;
import com.bienCriollas.stock.order.enums.SaleType;
import com.bienCriollas.stock.order.interfaces.IOrderService;
import com.bienCriollas.stock.stock.dto.StockDTO;
import com.bienCriollas.stock.stock.entity.Stock;
import com.bienCriollas.stock.stock.service.StockService;
import com.bienCriollas.stock.variety.entity.EmpanadaVariety;

import jakarta.persistence.EntityManager;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:order-batch;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.properties.hibernate.generate_statistics=true"
})
@Transactional
class OrderBatchIntegrationTest {
    @Autowired EntityManager em;
    @Autowired IOrderService orders;
    @Autowired StockService stock;
    private final LocalDate today = LocalDate.now(ZoneId.of("America/Argentina/Buenos_Aires"));

    private EmpanadaVariety variety(String name) {
        var v = EmpanadaVariety.builder().name(name).active(1).unitPrice(BigDecimal.ONE)
                .halfDozenPrice(BigDecimal.TEN).dozenPrice(BigDecimal.TEN).build();
        em.persist(v);
        return v;
    }

    private void add(OrderStatus status, LocalDate date, EmpanadaVariety v, int quantity) {
        var order = Order.builder().customer("Prueba").paymentType(PaymentType.EFECTIVO)
                .saleType(SaleType.PARTICULAR).orderTotal(BigDecimal.TEN)
                .cashAmount(BigDecimal.TEN).transferAmount(BigDecimal.ZERO)
                .deliveryDate(date).creationDate(today).status(status)
                .stockDiscounted(date == null || !date.isAfter(today)).build();
        order.getDetails().add(OrderDetail.builder().order(order).variety(v).quantity(quantity).build());
        em.persist(order);
    }

    private Statistics startCounting() {
        em.flush();
        em.clear();
        var stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        return stats;
    }

    @Test
    void pageContainsOnlyItsOwnItemsInThreeQueries() {
        var v = variety("Pollo");
        for (int i = 1; i <= 51; i++) add(OrderStatus.PENDIENTE, null, v, i);
        var stats = startCounting();
        var page = orders.getPagedOrders(OrderStatus.PENDIENTE, 0, 50);
        assertThat(page.getTotalElements()).isEqualTo(51);
        assertThat(page.getContent()).hasSize(50).allSatisfy(order -> {
            assertThat(order.items()).hasSize(1);
            assertThat(order.items().get(0).orderId()).isEqualTo(order.orderId());
        });
        var json = JsonMapper.builder().findAndAddModules().build().valueToTree(page.getContent().get(0));
        var first = json.get("detalles").get(0);
        assertThat(first.get("nombreVariedad").asString()).isEqualTo("Pollo");
        assertThat(first.get("idVariedad").asLong()).isEqualTo(v.getVarietyId());
        assertThat(first.get("cantidad").asInt()).isEqualTo(51);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(3);
        assertThat(orders.getPagedOrders(OrderStatus.PENDIENTE, 1, 50)
                .getContent().get(0).items().get(0).quantity()).isEqualTo(1);
        assertThat(orders.getPagedOrders(OrderStatus.PENDIENTE, 0, 1, false)
                .getContent().get(0).items()).isNull();
    }

    @Test
    void summaryAndStockUseTwoQueriesEachEvenForMissingStock() {
        assertThat(orders.getScheduledSummary()).isEqualTo(new ScheduledOrderSummaryDTO(0, 0, 0, 0));
        var v = variety("Carne");
        add(OrderStatus.PENDIENTE, today, v, 6);
        add(OrderStatus.PREPARADO, today.plusDays(1), v, 3);
        add(OrderStatus.PENDIENTE, today.plusDays(2), variety("Pollo"), 4);
        add(OrderStatus.ENTREGADO, today.plusDays(1), v, 10);
        add(OrderStatus.CANCELADO, today.plusDays(1), v, 10);
        var stats = startCounting();
        assertThat(orders.getScheduledSummary()).isEqualTo(new ScheduledOrderSummaryDTO(3, 1, 1, 7));
        assertThat(stats.getPrepareStatementCount()).isEqualTo(2);
        stats.clear();
        assertThat(orders.getCommittedStock()).hasSize(2).allSatisfy(row -> {
            assertThat(row.physicalStock()).isZero();
            assertThat(row.availableStock()).isEqualTo(-row.committedStock());
        });
        assertThat(stats.getPrepareStatementCount()).isEqualTo(2);
        assertThat(orders.getScheduledOrders(null, "", 0, 20).content()).allSatisfy(order -> assertThat(order.items()).hasSize(1));
    }

    @Test
    void scheduledPageLimitsDetailsAndKeepsFilteredDayTotals() {
        var v = variety("Pollo");
        var date = today.plusDays(2);
        for (int i = 1; i <= 50; i++) add(OrderStatus.PENDIENTE, date, v, i);
        add(OrderStatus.CANCELADO, date, v, 99);
        add(OrderStatus.PENDIENTE, today, v, 20);
        add(OrderStatus.PENDIENTE, date.plusDays(1), v, 4);
        var stats = startCounting();
        var page = orders.getScheduledOrders(date, " rUE ", 1, 20);
        assertThat(page.totalElements()).isEqualTo(50);
        assertThat(page.totalPages()).isEqualTo(3);
        assertThat(page.content()).hasSize(20);
        assertThat(page.content().get(0).items().get(0).quantity()).isEqualTo(21);
        assertThat(page.totalsByDate().get(date).orders()).isEqualTo(50);
        assertThat(page.totalsByDate().get(date).units()).isEqualTo(1275);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(4);
        assertThat(orders.getScheduledOrders(date, "", 2, 20).content()).hasSize(10);
        assertThat(orders.getScheduledOrders(null, "", 0, 100).totalElements()).isEqualTo(51);
        assertThat(orders.getScheduledOrders(null, "%", 0, 20).content()).isEmpty();
    }

    @Test
    void repeatedStockRowsAccumulateAndCarryOverOnlyOnce() {
        Long id = variety("Verdura").getVarietyId();
        stock.updateStock(List.of(new StockDTO(id, today.minusDays(1), 5),
                new StockDTO(id, today, 10), new StockDTO(id, today, 2)));
        em.flush();
        em.clear();
        var active = em.createQuery("from Stock s where s.active = 1", Stock.class).getSingleResult();
        assertThat(active.getAvailableStock()).isEqualTo(17);
        assertThat(active.getTotalStock()).isEqualTo(12);
    }
}
