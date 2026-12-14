package com.bienCriollas.stock.order.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

public record OrderItemDTO(
        @JsonIgnore Long orderId,
        @JsonProperty("idVariedad") Long varietyId,
        @JsonProperty("nombreVariedad") String varietyName,
        @JsonProperty("cantidad") Integer quantity) {}
