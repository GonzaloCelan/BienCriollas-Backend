package com.bienCriollas.stock.order.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.springframework.data.domain.Sort;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bienCriollas.stock.income.dto.DailyIncomeDTO;
import com.bienCriollas.stock.order.dto.OrderDetailRequestDTO;
import com.bienCriollas.stock.order.dto.OrderDetailResponseDTO;
import com.bienCriollas.stock.order.dto.OrderRequestDTO;
import com.bienCriollas.stock.order.dto.OrderResponseDTO;
import com.bienCriollas.stock.order.dto.CommittedStockDTO;
import com.bienCriollas.stock.order.dto.ScheduledOrdersPage;
import com.bienCriollas.stock.order.dto.ScheduledOrderSummaryDTO;
import com.bienCriollas.stock.order.interfaces.IOrderService;
import com.bienCriollas.stock.order.exception.OrderOperationNotAllowedException;
import com.bienCriollas.stock.order.exception.InvalidOrderException;
import com.bienCriollas.stock.order.exception.OrderNotFoundException;

import com.bienCriollas.stock.order.entity.OrderDetail;
import com.bienCriollas.stock.order.entity.Order;
import com.bienCriollas.stock.variety.entity.EmpanadaVariety;
import com.bienCriollas.stock.variety.service.VarietyLookup;
import com.bienCriollas.stock.order.dto.OrderItemDTO;
import com.bienCriollas.stock.stock.entity.Stock;

import com.bienCriollas.stock.order.repository.OrderDetailRepository;
import com.bienCriollas.stock.order.repository.OrderRepository;
import com.bienCriollas.stock.variety.repository.EmpanadaVarietyRepository;
import com.bienCriollas.stock.stock.service.StockService;
import com.bienCriollas.stock.stock.repository.StockRepository;

import com.bienCriollas.stock.order.enums.OrderStatus;
import com.bienCriollas.stock.order.enums.PaymentType;
import com.bienCriollas.stock.order.enums.SaleType;
import com.bienCriollas.stock.order.util.CustomerNameNormalizer;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class OrderService implements IOrderService {

    private static final ZoneId ARGENTINA_ZONE = ZoneId.of("America/Argentina/Buenos_Aires");

    private final OrderRepository orderRepository;


    private final StockService stockService;

    private final OrderDetailRepository orderDetailRepository;

    private final EmpanadaVarietyRepository empanadaVarietyRepository;

    private final StockRepository stockRepository;



    //Metodo para create un nuevo pedido

    @Override
    @Transactional
    public OrderResponseDTO createOrder(OrderRequestDTO orderRequest) {



        if (orderRequest == null) {
            throw new InvalidOrderException("El pedido no puede ser nulo");
        }
        validateOrderForUpdate(orderRequest);
        // ✅ Fecha de hoy en Argentina (evita desfasajes en Railway)
        LocalDate currentDate = today();
        validateDeliveryDate(orderRequest.deliveryDate(), currentDate);
        boolean scheduledForFuture = isFutureDelivery(orderRequest.deliveryDate(), currentDate);
        validateScheduledDeliveryTime(scheduledForFuture, orderRequest.deliveryTime());


     // 1) Parsear enums una sola vez
        SaleType saleType = parseEnum(SaleType.class, orderRequest.saleType(), "tipo de venta");
        PaymentType paymentType = parseEnum(PaymentType.class, orderRequest.paymentType(), "tipo de pago");
        LocalDateTime estimatedDeliveryDateTime = calculateEstimatedDeliveryDateTime(
                saleType,
                orderRequest.estimatedDeliveryMinutes());


        //Calcular montos según tipo de pago
        BigDecimal cashAmount = BigDecimal.ZERO;
        BigDecimal transferAmount = BigDecimal.ZERO;

        if (paymentType != null) {
            switch (paymentType) {
                case EFECTIVO:
                    cashAmount = orderRequest.orderTotal();
                    transferAmount = BigDecimal.ZERO;
                    break;

                case TRANSFERENCIA:
                    cashAmount = BigDecimal.ZERO;
                    transferAmount = orderRequest.orderTotal();
                    break;

                case COMBINADO:
                    BigDecimal requestCashAmount = orderRequest.cashAmount() != null
                            ? orderRequest.cashAmount()
                            : BigDecimal.ZERO;

                    BigDecimal requestTransferAmount = orderRequest.transferAmount() != null
                            ? orderRequest.transferAmount()
                            : BigDecimal.ZERO;

                    if (requestCashAmount.compareTo(BigDecimal.ZERO) < 0 || requestTransferAmount.compareTo(BigDecimal.ZERO) < 0) {
                        throw new InvalidOrderException("Los montos de pago no pueden ser negativos");
                    }

                    BigDecimal sum = requestCashAmount.add(requestTransferAmount);
                    if (sum.compareTo(orderRequest.orderTotal()) != 0) {
                        throw new InvalidOrderException(
                                "La suma de efectivo + transferencia (" + sum +
                                ") debe ser igual al total del pedido (" + orderRequest.orderTotal() + ")");
                    }

                    cashAmount = requestCashAmount;
                    transferAmount = requestTransferAmount;
                    break;

                default:
                    break;
            }
        }

        // Creamos el pedidos con estado PENDIENTE (siempre se guarda en pendiente)

        Order newOrder = Order.builder()
                .customer(CustomerNameNormalizer.normalize(orderRequest.customer()))
                .saleType(saleType)
                .paymentType(paymentType)
                .pedidosYaOrderNumber(orderRequest.pedidosYaOrderNumber() != null ? orderRequest.pedidosYaOrderNumber() : null)
                .deliveryTime(orderRequest.deliveryTime())
                .fechaHoraEstimadaDelivery(estimatedDeliveryDateTime)
                .creationDate(currentDate)
                .deliveryDate(orderRequest.deliveryDate())
                .stockDiscounted(!scheduledForFuture)
                .cashAmount(cashAmount)
                .transferAmount(transferAmount)
                .orderTotal(orderRequest.orderTotal() != null ? orderRequest.orderTotal() : BigDecimal.ZERO)
                .pagado(Boolean.TRUE.equals(orderRequest.pagado()))
                .status(OrderStatus.PENDIENTE)
                .build();

        // Guardamos el pedido para obtener su ID y poder asociar los detalles


        Order savedOrder = orderRepository.save(newOrder);

        // Agrupamos y bloqueamos todas las variedades en orden antes de descontar.
        // Así dos pedidos simultáneos nunca pisan el valor de stock del otro.
        List<OrderDetailRequestDTO> orderDetails = orderRequest.details();
        Map<Long, EmpanadaVariety> varieties = VarietyLookup.loadRequired(
                empanadaVarietyRepository, orderDetails.stream().map(OrderDetailRequestDTO::varietyId).toList());
        TreeMap<Long, Integer> quantities = new TreeMap<>();

        for (OrderDetailRequestDTO det : orderDetails) {
            accumulateQuantity(quantities, det.varietyId(), det.quantity());
        }

        if (!scheduledForFuture) {
            stockService.adjustAvailability(negate(quantities));
        }

        for (OrderDetailRequestDTO det : orderDetails) {
            OrderDetail detail = OrderDetail.builder()
                    .order(newOrder)
                    .variety(varieties.get(det.varietyId()))
                    .quantity(det.quantity())
                    .build();
            orderDetailRepository.save(detail);
            newOrder.getDetails().add(detail);
        }

        //Retornamos el pedido guardado como DTO
        return toDto(savedOrder);


    }

    @Override
    @Transactional
    public OrderResponseDTO updateOrder(Long orderId, OrderRequestDTO orderRequest) {
        if (orderRequest == null) {
            throw new InvalidOrderException("El pedido no puede ser nulo");
        }

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));

        if (order.getStatus() != OrderStatus.PENDIENTE && order.getStatus() != OrderStatus.PREPARADO) {
            throw new OrderOperationNotAllowedException(
                    "Solo se puede editar un pedido que esté PENDIENTE o PREPARADO");
        }

        validateOrderForUpdate(orderRequest);
        LocalDate currentDate = today();
        validateDeliveryDate(orderRequest.deliveryDate(), currentDate);
        validateScheduledDeliveryTime(
                isFutureDelivery(orderRequest.deliveryDate(), currentDate),
                orderRequest.deliveryTime());

        SaleType saleType = parseEnum(SaleType.class, orderRequest.saleType(), "tipo de venta");
        PaymentType paymentType = parseEnum(PaymentType.class, orderRequest.paymentType(), "tipo de pago");
        PaymentAmounts amounts = calculatePaymentAmounts(orderRequest, paymentType);
        LocalDateTime estimatedDeliveryDateTime = order.getFechaHoraEstimadaDelivery();
        if (saleType != SaleType.PEDIDOS_YA || orderRequest.estimatedDeliveryMinutes() != null) {
            estimatedDeliveryDateTime = calculateEstimatedDeliveryDateTime(
                    saleType,
                    orderRequest.estimatedDeliveryMinutes());
        }

        Map<Long, EmpanadaVariety> newVarieties = new HashMap<>();
        for (OrderDetail detail : order.getDetails()) {
            newVarieties.put(detail.getVariety().getVarietyId(), detail.getVariety());
        }
        List<Long> missing = orderRequest.details().stream().map(OrderDetailRequestDTO::varietyId)
                .filter(id -> !newVarieties.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            newVarieties.putAll(VarietyLookup.loadRequired(empanadaVarietyRepository, missing));
        }
        TreeMap<Long, Integer> previousQuantities = getOrderQuantities(order);
        TreeMap<Long, Integer> newQuantities = new TreeMap<>();

        for (OrderDetailRequestDTO detailRequest : orderRequest.details()) {
            accumulateQuantity(newQuantities, detailRequest.varietyId(), detailRequest.quantity());
        }

        boolean stockWasDiscounted = !Boolean.FALSE.equals(order.getStockDiscounted());
        boolean wasFuture = isFutureDelivery(order.getDeliveryDate(), currentDate);
        boolean willBeFuture = isFutureDelivery(orderRequest.deliveryDate(), currentDate);
        boolean stockWillBeDiscounted;
        TreeMap<Long, Integer> stockChanges = new TreeMap<>();

        if (!stockWasDiscounted) {
            stockWillBeDiscounted = !willBeFuture;
            if (stockWillBeDiscounted) {
                addChanges(stockChanges, negate(newQuantities));
            }
        } else if (!wasFuture && willBeFuture && order.getStatus() == OrderStatus.PENDIENTE) {
            stockWillBeDiscounted = false;
            addChanges(stockChanges, previousQuantities);
        } else {
            stockWillBeDiscounted = true;
            addChanges(stockChanges, previousQuantities);
            addChanges(stockChanges, negate(newQuantities));
        }

        stockService.adjustAvailability(stockChanges);
        order.getDetails().clear();

        order.setCustomer(CustomerNameNormalizer.normalize(orderRequest.customer()));
        order.setSaleType(saleType);
        order.setPaymentType(paymentType);
        order.setPedidosYaOrderNumber(orderRequest.pedidosYaOrderNumber());
        order.setDeliveryTime(orderRequest.deliveryTime());
        order.setFechaHoraEstimadaDelivery(estimatedDeliveryDateTime);
        order.setDeliveryDate(orderRequest.deliveryDate());
        order.setStockDiscounted(stockWillBeDiscounted);
        order.setCashAmount(amounts.cash());
        order.setTransferAmount(amounts.transfer());
        order.setOrderTotal(orderRequest.orderTotal());
        if (orderRequest.pagado() != null) {
            order.setPagado(orderRequest.pagado());
        }

        for (OrderDetailRequestDTO detailRequest : orderRequest.details()) {
            order.getDetails().add(OrderDetail.builder()
                    .order(order)
                    .variety(newVarieties.get(detailRequest.varietyId()))
                    .quantity(detailRequest.quantity())
                    .build());
        }

        Order updatedOrder = orderRepository.save(order);
        return toDto(updatedOrder);
    }




    //Metodo para actualizar el estado de un pedido

    @Override
    @Transactional
    public boolean updateOrderStatus(Long orderId, OrderStatus newStatus) {

        if (newStatus == null) {
            throw new InvalidOrderException("El nuevo estado es obligatorio");
        }

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));

        OrderStatus previousStatus = order.getStatus();
        if (previousStatus == newStatus) {
            return true;
        }

        if (!isTransitionAllowed(previousStatus, newStatus)) {
            throw new OrderOperationNotAllowedException(
                    "No se permite cambiar el pedido de " + previousStatus + " a " + newStatus);
        }

        if (newStatus == OrderStatus.CANCELADO) {
            // Un pedido preparado ya fue elaborado: al cancelarlo se pierde el producto
            // y el stock físico debe permanecer descontado. Solo un pendiente libera stock.
            if (previousStatus == OrderStatus.PENDIENTE) {
                if (!Boolean.FALSE.equals(order.getStockDiscounted())) {
                    returnStockForCancellation(order);
                }
                order.setStockDiscounted(false);
            }

            // ✅ Si es PEDIDOS_YA, liberamos el número para poder reutilizarlo
            if (order.getSaleType() == SaleType.PEDIDOS_YA) {
                order.setPedidosYaOrderNumber(null);
            }

            // ✅ Al cancelar, resetear montos
            order.setCashAmount(BigDecimal.ZERO);
            order.setTransferAmount(BigDecimal.ZERO);
            order.setOrderTotal(BigDecimal.ZERO);
        }

        if (newStatus == OrderStatus.PREPARADO || newStatus == OrderStatus.ENTREGADO) {
            applyStockIfNeeded(order);
        }

        if (newStatus == OrderStatus.ENTREGADO) {
            order.setPagado(true);
        }

        order.setStatus(newStatus);
        orderRepository.save(order);
        return true;
    }

    @Override
    @Transactional
    public OrderResponseDTO updatePaidStatus(Long orderId, boolean pagado) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));

        if (order.getStatus() == OrderStatus.ENTREGADO && !pagado) {
            throw new OrderOperationNotAllowedException(
                    "Un pedido entregado no puede quedar pendiente de pago.");
        }

        order.setPagado(pagado);
        return toDto(orderRepository.save(order));
    }

    @Override
    @Transactional
    public OrderResponseDTO updateDeliveryEta(Long orderId, Integer minutes) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));

        if (order.getSaleType() != SaleType.PEDIDOS_YA) {
            throw new OrderOperationNotAllowedException(
                    "El tiempo estimado del delivery solo aplica a pedidos de PedidosYa.");
        }

        order.setFechaHoraEstimadaDelivery(
                calculateEstimatedDeliveryDateTime(order.getSaleType(), minutes));
        return toDto(orderRepository.save(order));
    }


    @Override
    @Transactional
    public boolean updatePaymentType(
            Long orderId,
            PaymentType newPaymentType,
            BigDecimal cashAmount,
            BigDecimal transferAmount) {

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));

        if (order.getStatus() != OrderStatus.PENDIENTE && order.getStatus() != OrderStatus.PREPARADO) {
            throw new OrderOperationNotAllowedException(
                    "Solo se puede cambiar el tipo de pago si el pedido está PENDIENTE o PREPARADO");
        }

        if (newPaymentType == null) {
            throw new InvalidOrderException("El nuevo tipo de pago no puede ser nulo");
        }

        BigDecimal total = order.getOrderTotal();

        switch (newPaymentType) {
            case EFECTIVO -> {
                order.setPaymentType(PaymentType.EFECTIVO);
                order.setCashAmount(total);
                order.setTransferAmount(BigDecimal.ZERO);
            }
            case TRANSFERENCIA -> {
                order.setPaymentType(PaymentType.TRANSFERENCIA);
                order.setCashAmount(BigDecimal.ZERO);
                order.setTransferAmount(total);
            }
            case COMBINADO -> {
                if (cashAmount == null || transferAmount == null) {
                    throw new InvalidOrderException(
                            "Para COMBINADO tenés que enviar montoEfectivo y montoTransferencia");
                }
                if (cashAmount.compareTo(BigDecimal.ZERO) < 0
                        || transferAmount.compareTo(BigDecimal.ZERO) < 0) {
                    throw new InvalidOrderException("Los montos de pago no pueden ser negativos");
                }
                if (cashAmount.add(transferAmount).compareTo(total) != 0) {
                    throw new InvalidOrderException(
                            "La suma de efectivo + transferencia debe ser igual al total del pedido");
                }

                order.setPaymentType(PaymentType.COMBINADO);
                order.setCashAmount(cashAmount);
                order.setTransferAmount(transferAmount);
            }
        }

        orderRepository.save(order);
        return true;
    }

    //Metodo para obtener todos los pedidos, con filtro opcional por estado
    @Override
    @Transactional(readOnly = true)
    public List<OrderResponseDTO> getAllOrders(OrderStatus status) {

        List<Order> orders;

        if (status != null) {
            orders = orderRepository.findByStatus(status);
        } else {
            orders = orderRepository.findAll();
        }

        return orders.stream().map(this::toDto).toList();

}

    //Metodo para obtener todos los pedidos por fecha de creacion

    @Override
    @Transactional(readOnly = true)
    public List<OrderResponseDTO> getOrdersByDate(LocalDate startDate) {

        return orderRepository.findDailyOrders(startDate).stream()
                .map(this::toDto)
                .toList();
}

    //Metodo para obtener los detalles de un pedido por su id

    @Override
    @Transactional(readOnly = true)
    public List<OrderDetailResponseDTO> getOrderDetails(Long orderId) {

        Order existingOrder = orderRepository.findById(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));

        List<OrderDetail> details = existingOrder.getDetails();

        if (details.isEmpty()) {
            throw new OrderNotFoundException(
                    "No se encontraron detalles para el pedido con id " + orderId);
        }

        return details.stream()
                .map(detail -> new OrderDetailResponseDTO(
                        existingOrder.getCustomer(),
                        detail.getVariety().getVarietyId(),
                        detail.getVariety().getName(),
                        detail.getQuantity(),
                        existingOrder.getOrderTotal(),
                        existingOrder.getSaleType(),
                        existingOrder.getPaymentType(),
                        existingOrder.isPagado()
                ))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Page<OrderResponseDTO> getPagedOrders(OrderStatus status, int page, int size) {

        return getPagedOrders(status, page, size, true);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<OrderResponseDTO> getPagedOrders(OrderStatus status, int page, int size, boolean includeItems) {
        // ORDEN personalizado
        Sort.TypedSort<Order> orderSort = Sort.sort(Order.class);
        Sort sort = orderSort.by(Order::getSaleType).ascending()
                .and(orderSort.by(Order::getDeliveryTime).ascending())
                .and(orderSort.by(Order::getOrderId).descending());

        Pageable pageable = PageRequest.of(page, size, sort);

        // 🔹 solo pedidos del día (fechaCreacion = hoy)
        LocalDate today = today();
        // si querés zona explícita:
        // LocalDate hoy = LocalDate.now(ZoneId.of("America/Argentina/Buenos_Aires"));

        Page<Order> orders =
                orderRepository.findDailyOrdersByStatus(status, today, pageable);

        return includeItems ? withItems(orders) : orders.map(this::toDto);
    }





    @Transactional(readOnly = true)
    public Page<OrderResponseDTO> getPagedOrdersByStatusAndDate(
            OrderStatus status,
            LocalDate date,   // la fecha seleccionada en caja
            int page,
            int size
    ) {
        if (date == null) {
            date = LocalDate.now(ZoneId.of("America/Argentina/Buenos_Aires"));
        }

        Sort.TypedSort<Order> orderSort = Sort.sort(Order.class);
        Pageable pageable = PageRequest.of(
                page,
                size,
                orderSort.by(Order::getOrderId).descending());

        return withItems(orderRepository.findDailyOrdersByStatus(status, date, pageable));
    }

    // Paginar primero evita multiplicar filas o paginar en memoria por un join de colección.
    private Map<Long, List<OrderItemDTO>> itemsFor(List<Order> orders) {
        if (orders.isEmpty()) return Map.of();
        List<Long> ids = orders.stream().map(Order::getOrderId).toList();
        return orderDetailRepository.findItemsForOrders(ids).stream()
                .collect(Collectors.groupingBy(OrderItemDTO::orderId));
    }

    private Page<OrderResponseDTO> withItems(Page<Order> orders) {
        var items = itemsFor(orders.getContent());
        return orders.map(order -> toDto(order, items.getOrDefault(order.getOrderId(), List.of())));
    }

    private OrderResponseDTO toDto(Order p) {
        return toDto(p, null);
    }

    private OrderResponseDTO toDto(Order p, List<OrderItemDTO> items) {
        LocalDate currentDate = today();
        return new OrderResponseDTO(
                p.getOrderId(),
                p.getCustomer(), // o p.getCustomer().getNombre() si tenés entidad Cliente
                p.getSaleType() == null ? null : p.getSaleType().name(), // si es enum
                p.getPaymentType()  == null ? null : p.getPaymentType().name(),  // si es enum
                p.getPedidosYaOrderNumber(), // tu campo de PedidosYa
                p.getDeliveryTime(),
                p.getFechaHoraEstimadaDelivery(),
                p.getOrderTotal(),
                p.isPagado(),
                p.getStatus(),
                p.getCreationDate(),
                p.getDeliveryDate(),
                p.getCreatedAt(),
                isFutureDelivery(p.getDeliveryDate(), currentDate),
                p.getDeliveryDate() != null && p.getDeliveryDate().isEqual(currentDate),
                !Boolean.FALSE.equals(p.getStockDiscounted()),
                items
        );
    }


    @Override
    @Transactional(readOnly = true)
    public ScheduledOrdersPage getScheduledOrders(LocalDate deliveryDate, String customer, int page, int size) {
        if (page < 0 || size < 1 || size > 100 || (long) page * size > Integer.MAX_VALUE) {
            throw new InvalidOrderException("Página inválida o tamaño fuera del rango 1 a 100");
        }
        String query = customer == null ? "" : customer.strip();
        var orders = orderRepository.findScheduledPage(
                deliveryDate == null ? today().plusDays(1) : deliveryDate,
                deliveryDate, query, OrderStatus.CANCELADO, PageRequest.of(page, size));
        var dates = orders.getContent().stream().map(Order::getDeliveryDate).distinct().toList();
        var totals = new java.util.HashMap<LocalDate, ScheduledOrdersPage.DayTotals>();
        if (!dates.isEmpty()) {
            for (var row : orderRepository.scheduledDayTotals(dates, query, OrderStatus.CANCELADO)) {
                totals.put(row.getDayKey(), new ScheduledOrdersPage.DayTotals(row.getOrdersCount(), row.getUnits()));
            }
        }
        return new ScheduledOrdersPage(withItems(orders).getContent(), page, size,
                orders.getTotalElements(), orders.getTotalPages(), totals);
    }

    @Override
    @Transactional(readOnly = true)
    public ScheduledOrderSummaryDTO getScheduledSummary() {
        LocalDate currentDate = today();
        var counts = orderRepository.countScheduled(currentDate, currentDate.plusDays(1),
                Set.of(OrderStatus.PENDIENTE, OrderStatus.PREPARADO));
        long committedUnits = orderDetailRepository.totalCommittedUnits(
                currentDate, Set.of(OrderStatus.CANCELADO, OrderStatus.ENTREGADO));
        return new ScheduledOrderSummaryDTO(counts.getTotal(), counts.getForToday(),
                counts.getForTomorrow(), committedUnits);
    }

    @Override
    @Transactional(readOnly = true)
    public List<CommittedStockDTO> getCommittedStock() {
        var rows = orderDetailRepository.sumCommittedStockByVariety(
                today(), Set.of(OrderStatus.CANCELADO, OrderStatus.ENTREGADO));
        if (rows.isEmpty()) return List.of();

        List<Long> ids = rows.stream().map(row -> ((Number) row[0]).longValue()).toList();
        Map<Long, Long> available = stockRepository.findByVarietyIdInAndActive(ids, 1).stream()
                .collect(Collectors.toMap(Stock::getVarietyId, stock -> stock.getAvailableStock().longValue()));
        return rows.stream().map(row -> {
                    Long varietyId = ((Number) row[0]).longValue();
                    String varietyName = (String) row[1];
                    long committed = ((Number) row[2]).longValue();
                    long physical = available.getOrDefault(varietyId, 0L);
                    return new CommittedStockDTO(
                            varietyId,
                            varietyName,
                            physical,
                            committed,
                            physical - committed);
                })
                .toList();
    }

    @Override
    public DailyIncomeDTO calculateDailyIncome(LocalDate date, OrderStatus status) {

        List<Order> orders = orderRepository.findDailyOrders(date).stream()
                .filter(order -> order.getStatus() == status)
                .toList();
        if(orders.isEmpty()) {
            throw new OrderNotFoundException(
                    "No se encontraron pedidos para la fecha " + date + " y estado " + status);
        }

        BigDecimal cashIncome = BigDecimal.ZERO;
        BigDecimal transferIncome = BigDecimal.ZERO;
        for (Order order : orders) {
            if (order.getSaleType() == SaleType.PEDIDOS_YA) {
                continue;
            }
            if (order.getPaymentType() == PaymentType.EFECTIVO
                    || order.getPaymentType() == PaymentType.COMBINADO) {
                cashIncome = cashIncome.add(order.getCashAmount());
            }
            if (order.getPaymentType() == PaymentType.TRANSFERENCIA
                    || order.getPaymentType() == PaymentType.COMBINADO) {
                transferIncome = transferIncome.add(
                        order.getTransferAmount());
            }
        }

        BigDecimal totalIncome = cashIncome.add(transferIncome);

        return new DailyIncomeDTO(cashIncome, transferIncome, totalIncome);
    }


    private void returnStockForCancellation(Order order) {
        stockService.adjustAvailability(getOrderQuantities(order));
    }

    private void applyStockIfNeeded(Order order) {
        if (!Boolean.FALSE.equals(order.getStockDiscounted())) {
            return;
        }
        stockService.adjustAvailability(negate(getOrderQuantities(order)));
        order.setStockDiscounted(true);
    }

    private TreeMap<Long, Integer> getOrderQuantities(Order order) {
        TreeMap<Long, Integer> quantities = new TreeMap<>();
        for (OrderDetail detail : order.getDetails()) {
            accumulateQuantity(
                    quantities,
                    detail.getVariety().getVarietyId(),
                    detail.getQuantity());
        }
        return quantities;
    }

    private void accumulateQuantity(Map<Long, Integer> quantities, Long varietyId, int change) {
        Integer currentQuantity = quantities.get(varietyId);
        quantities.put(
                varietyId,
                currentQuantity == null ? change : Math.addExact(currentQuantity, change));
    }

    private TreeMap<Long, Integer> negate(Map<Long, Integer> quantities) {
        TreeMap<Long, Integer> result = new TreeMap<>();
        quantities.forEach((varietyId, quantity) -> result.put(varietyId, -quantity));
        return result;
    }

    private void addChanges(Map<Long, Integer> target, Map<Long, Integer> changes) {
        changes.forEach((varietyId, quantity) -> accumulateQuantity(target, varietyId, quantity));
    }

    private LocalDate today() {
        return LocalDate.now(ARGENTINA_ZONE);
    }

    private LocalDateTime argentinaNow() {
        return LocalDateTime.now(ARGENTINA_ZONE).truncatedTo(ChronoUnit.SECONDS);
    }

    private LocalDateTime calculateEstimatedDeliveryDateTime(
            SaleType saleType,
            Integer estimatedDeliveryMinutes) {
        if (estimatedDeliveryMinutes != null && estimatedDeliveryMinutes <= 0) {
            throw new InvalidOrderException(
                    "El tiempo estimado del delivery debe ser mayor a cero.");
        }
        if (saleType != SaleType.PEDIDOS_YA || estimatedDeliveryMinutes == null) {
            return null;
        }
        return argentinaNow().plusMinutes(estimatedDeliveryMinutes);
    }

    private boolean isFutureDelivery(LocalDate deliveryDate, LocalDate currentDate) {
        return deliveryDate != null && deliveryDate.isAfter(currentDate);
    }

    private void validateDeliveryDate(LocalDate deliveryDate, LocalDate currentDate) {
        if (deliveryDate != null && deliveryDate.isBefore(currentDate)) {
            throw new InvalidOrderException("La fecha de entrega no puede ser anterior a la fecha actual");
        }
    }

    private void validateScheduledDeliveryTime(boolean scheduledForFuture, LocalTime deliveryTime) {
        if (scheduledForFuture && deliveryTime == null) {
            throw new InvalidOrderException("La hora de entrega es obligatoria para un pedido programado");
        }
    }

    private boolean isTransitionAllowed(OrderStatus currentStatus, OrderStatus newStatus) {
        return switch (currentStatus) {
            case PENDIENTE -> newStatus == OrderStatus.PREPARADO
                    || newStatus == OrderStatus.CANCELADO;
            case PREPARADO -> newStatus == OrderStatus.ENTREGADO
                    || newStatus == OrderStatus.CANCELADO;
            case ENTREGADO, CANCELADO -> false;
        };
    }

    private void validateOrderForUpdate(OrderRequestDTO orderRequest) {
        if (orderRequest.customer() == null || orderRequest.customer().isBlank()) {
            throw new InvalidOrderException("El nombre del cliente es obligatorio");
        }
        if (orderRequest.orderTotal() == null || orderRequest.orderTotal().compareTo(BigDecimal.ZERO) < 0) {
            throw new InvalidOrderException("El total del pedido no puede ser nulo ni negativo");
        }
        if (orderRequest.details() == null || orderRequest.details().isEmpty()) {
            throw new InvalidOrderException("El pedido debe tener al menos un detalle");
        }

        for (OrderDetailRequestDTO detail : orderRequest.details()) {
            if (detail == null || detail.varietyId() == null) {
                throw new InvalidOrderException("Cada detalle debe indicar una variedad");
            }
            if (detail.quantity() == null || detail.quantity() <= 0) {
                throw new InvalidOrderException("La cantidad de cada detalle debe ser mayor a cero");
            }
        }
    }

    private PaymentAmounts calculatePaymentAmounts(OrderRequestDTO orderRequest, PaymentType paymentType) {
        return switch (paymentType) {
            case EFECTIVO -> new PaymentAmounts(orderRequest.orderTotal(), BigDecimal.ZERO);
            case TRANSFERENCIA -> new PaymentAmounts(BigDecimal.ZERO, orderRequest.orderTotal());
            case COMBINADO -> {
                BigDecimal cash = orderRequest.cashAmount() == null
                        ? BigDecimal.ZERO
                        : orderRequest.cashAmount();
                BigDecimal transfer = orderRequest.transferAmount() == null
                        ? BigDecimal.ZERO
                        : orderRequest.transferAmount();

                if (cash.compareTo(BigDecimal.ZERO) < 0
                        || transfer.compareTo(BigDecimal.ZERO) < 0) {
                    throw new InvalidOrderException("Los montos de pago no pueden ser negativos");
                }

                BigDecimal sum = cash.add(transfer);
                if (sum.compareTo(orderRequest.orderTotal()) != 0) {
                    throw new InvalidOrderException(
                            "La suma de efectivo + transferencia debe ser igual al total del pedido");
                }

                yield new PaymentAmounts(cash, transfer);
            }
        };
    }

    private <E extends Enum<E>> E parseEnum(Class<E> enumType, String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new InvalidOrderException("El " + fieldName + " es obligatorio");
        }

        try {
            return Enum.valueOf(enumType, value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new InvalidOrderException("El " + fieldName + " no es válido: " + value);
        }
    }

    private record PaymentAmounts(BigDecimal cash, BigDecimal transfer) {
    }



}
