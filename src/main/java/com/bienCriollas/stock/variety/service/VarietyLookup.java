package com.bienCriollas.stock.variety.service;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.bienCriollas.stock.variety.entity.EmpanadaVariety;
import com.bienCriollas.stock.variety.exception.VarietyNotFoundException;
import com.bienCriollas.stock.variety.repository.EmpanadaVarietyRepository;

public final class VarietyLookup {
    private VarietyLookup() {}

    public static Map<Long, EmpanadaVariety> loadRequired(
            EmpanadaVarietyRepository repository, List<Long> ids) {
        List<Long> uniqueIds = ids.stream().distinct().toList();
        Map<Long, EmpanadaVariety> byId = repository.findAllById(uniqueIds).stream()
                .collect(Collectors.toMap(EmpanadaVariety::getVarietyId, Function.identity()));
        for (Long id : uniqueIds) {
            if (!byId.containsKey(id)) throw new VarietyNotFoundException(id);
        }
        return byId;
    }
}
