package com.bienCriollas.stock.variety;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.support.AbstractMessageChannel;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.bienCriollas.stock.variety.controller.CatalogController;
import com.bienCriollas.stock.variety.dto.UpdatePriceDTO;
import com.bienCriollas.stock.variety.entity.EmpanadaVariety;
import com.bienCriollas.stock.variety.exception.VarietyNotFoundException;
import com.bienCriollas.stock.variety.repository.EmpanadaVarietyRepository;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class CatalogRealtimeTest {
    @Autowired CacheManager caches;
    @Autowired CatalogController controller;
    @Autowired EmpanadaVarietyRepository repository;
    @Autowired @Qualifier("brokerChannel") AbstractMessageChannel broker;

    @Test
    void notifiesOnlyAfterSuccessfulUpdateAndCacheEviction() {
        var cache = java.util.Objects.requireNonNull(caches.getCache("catalogo-empanadas"));
        cache.clear();
        EmpanadaVariety variety = repository.save(EmpanadaVariety.builder()
                .name("Prueba catálogo en vivo").active(1).unitPrice(BigDecimal.ONE)
                .halfDozenPrice(BigDecimal.TEN).dozenPrice(BigDecimal.TEN).build());
        Long id = variety.getVarietyId();
        List<String> events = new ArrayList<>();
        ChannelInterceptor listener = new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                if ("/topic/catalogo".equals(SimpMessageHeaderAccessor.getDestination(message.getHeaders()))) {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                    events.add(new String((byte[]) message.getPayload(), java.nio.charset.StandardCharsets.UTF_8));
                    var item = controller.getCatalog().getBody().stream()
                            .filter(v -> v.getVarietyId().equals(id)).findFirst().orElseThrow();
                    assertEquals(0, item.getUnitPrice().compareTo(BigDecimal.TEN));
                }
                return message;
            }
        };
        broker.addInterceptor(listener);
        try {
            var original = controller.getCatalog().getBody().stream()
                    .filter(v -> v.getVarietyId().equals(id)).findFirst().orElseThrow();
            assertEquals(0, original.getUnitPrice().compareTo(BigDecimal.ONE));
            assertNotNull(cache.get(org.springframework.cache.interceptor.SimpleKey.EMPTY));
            var prices = new UpdatePriceDTO(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN);
            assertThrows(VarietyNotFoundException.class, () -> controller.updatePrices(-1L, prices));
            assertTrue(events.isEmpty());
            controller.updatePrices(id, prices);
            assertEquals(List.of("PRECIOS_ACTUALIZADOS"), events);
        } finally {
            broker.removeInterceptor(listener);
            cache.clear();
            repository.deleteById(id);
        }
    }
}
