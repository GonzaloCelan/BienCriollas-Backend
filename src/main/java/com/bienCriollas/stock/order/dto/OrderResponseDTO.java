package com.bienCriollas.stock.order.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import com.fasterxml.jackson.annotation.JsonInclude;

import com.bienCriollas.stock.order.enums.OrderStatus;
import com.fasterxml.jackson.annotation.JsonProperty;

public record OrderResponseDTO(
        @JsonProperty("idPedido") Long orderId,
        @JsonProperty("cliente") String customer,
        @JsonProperty("tipoVenta") String saleType,
        @JsonProperty("tipoPago") String paymentType,
        @JsonProperty("numeroPedidoPedidosYa") String pedidosYaOrderNumber,
        @JsonProperty("horaEntrega") LocalTime deliveryTime,
        @JsonProperty("fechaHoraEstimadaDelivery") LocalDateTime estimatedDeliveryDateTime,
        @JsonProperty("totalPedido") BigDecimal orderTotal,
        @JsonProperty("pagado") boolean pagado,
        @JsonProperty("estadoPedido") OrderStatus orderStatus,
        @JsonProperty("fechaPedido") LocalDate creationDate,
        @JsonProperty("fechaEntrega") LocalDate deliveryDate,
        @JsonProperty("createdAt") LocalDateTime createdAt,
        @JsonProperty("scheduled") Boolean scheduled,
        @JsonProperty("deliveryToday") Boolean deliveryToday,
        @JsonProperty("stockDiscounted") Boolean stockDiscounted,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("detalles") List<OrderItemDTO> items) {}
