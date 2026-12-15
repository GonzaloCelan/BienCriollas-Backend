package com.bienCriollas.stock.order.dto;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public record ScheduledOrdersPage(List<OrderResponseDTO> content, int number, int size,
        long totalElements, int totalPages, Map<LocalDate, DayTotals> totalsByDate) {
    public record DayTotals(long orders, long units) {}
}
