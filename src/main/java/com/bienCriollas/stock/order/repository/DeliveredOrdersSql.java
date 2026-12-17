package com.bienCriollas.stock.order.repository;

/** Fuente para informes, con inicio inclusivo y fin exclusivo en ambas ramas. */
public final class DeliveredOrdersSql {
    private DeliveredOrdersSql() {}

    // La fecha de entrega tiene prioridad. Solo los pedidos sin ella usan la de creación.
    // Así MySQL puede buscar por fecha_entrega y por (estado, fecha_pedido).
    // La proyección debe ser SQL constante del repositorio. Los valores se enlazan por JDBC.
    public static String inRange(String columns) {
        return """
                (
                    SELECT fecha_entrega AS fecha_comercial, %1$s
                    FROM pedido
                    WHERE estado = 'ENTREGADO' AND fecha_entrega >= ? AND fecha_entrega < ?
                    UNION ALL
                    SELECT fecha_pedido AS fecha_comercial, %1$s
                    FROM pedido
                    WHERE estado = 'ENTREGADO' AND fecha_pedido >= ? AND fecha_pedido < ?
                      AND fecha_entrega IS NULL
                ) p
                """.formatted(columns);
    }
}
