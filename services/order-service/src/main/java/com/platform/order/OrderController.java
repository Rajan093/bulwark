package com.platform.order;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.platform.order.Errors.*;
import com.platform.order.OrderRepository.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
public class OrderController {
    public record ItemDto(@NotBlank String productId, @Min(1) int quantity) {}
    public record PlaceOrderRequest(@NotEmpty List<@Valid ItemDto> items) {}
    public record RefundRequest(@NotNull @DecimalMin("0.01") BigDecimal amount, String reason) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OrderView(String id, String customerId, String status, BigDecimal total, String currency, String failureReason,
                            Instant createdAt, Instant deliveredAt, boolean cleanupPending, List<Item> items, List<SagaStep> saga) {
        static OrderView of(Order o, List<SagaStep> saga) {
            return new OrderView(o.id(), o.customerId(), o.status(), o.total(), o.currency(), o.failureReason(),
                o.createdAt(), o.deliveredAt(), o.cleanupPending(), o.items(), saga);
        }
    }

    private final OrderService service;
    private final JdbcTemplate jdbc;
    public OrderController(OrderService service, JdbcTemplate jdbc) { this.service = service; this.jdbc = jdbc; }

    @PostMapping("/orders")
    public ResponseEntity<OrderView> place(@AuthenticationPrincipal Jwt jwt,
                                           @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                           @Valid @RequestBody PlaceOrderRequest req) {
        Order o = service.place(Actor.from(jwt), key,
            req.items().stream().map(i -> new OrderService.ItemRequest(i.productId(), i.quantity())).toList());
        HttpStatus status = switch (o.status()) {
            case "CONFIRMED" -> HttpStatus.CREATED;
            case "FAILED" -> HttpStatus.CONFLICT;
            default -> HttpStatus.ACCEPTED;          // PENDING / COMPENSATION_PENDING: still being sorted out, poll GET /orders/{id}
        };
        return ResponseEntity.status(status).body(OrderView.of(o, service.sagaLog(o.id())));
    }

    @GetMapping("/orders")
    public List<OrderView> mine(@AuthenticationPrincipal Jwt jwt) {
        return service.mine(Actor.from(jwt)).stream().map(o -> OrderView.of(o, null)).toList();
    }

    @GetMapping("/orders/{id}")
    public OrderView get(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
        Order o = service.get(Actor.from(jwt), id);
        return OrderView.of(o, service.sagaLog(id));
    }

    @PostMapping("/orders/{id}/cancel")
    public OrderView cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
        Order o = service.cancel(Actor.from(jwt), id);
        return OrderView.of(o, service.sagaLog(id));
    }

    @PostMapping("/orders/{id}/refunds")
    public Map<String, Object> refund(@AuthenticationPrincipal Jwt jwt, @PathVariable String id,
                                      @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                      @Valid @RequestBody RefundRequest req) {
        return service.refund(Actor.from(jwt), id, req.amount(), req.reason(), key);
    }

    // ---- public catalog (read-only) ----
    /** Shortest id first, then alphabetical: p-2 comes before p-10 (plain ORDER BY id would put p-10 first). */
    @GetMapping("/products")
    public List<Map<String, Object>> products() {
        return jdbc.queryForList("SELECT id, name, price, category, description FROM product ORDER BY length(id), id");
    }

    // ---- admin: catalogue upkeep (used by scripts/seed-demo.sh) ----
    public record ProductRequest(@NotBlank @Size(max = 200) String name,
                                 @NotNull @DecimalMin("0.01") @DecimalMax("10000000") BigDecimal price,
                                 @NotBlank @Size(max = 64) @Pattern(regexp = "[a-z0-9-]+") String category,
                                 @Size(max = 500) String description) {}

    /** Create or update one product. Orders already placed keep the price they were charged (order_item.unit_price). */
    @PutMapping("/admin/products/{id}")
    public Map<String, Object> upsertProduct(@PathVariable String id, @Valid @RequestBody ProductRequest req) {
        if (!id.matches("[A-Za-z0-9-]{1,64}")) throw new BadRequestException("product id: letters, digits and '-' only, at most 64");
        jdbc.update("INSERT INTO product (id, name, price, category, description) VALUES (?, ?, ?, ?, ?) " +
                    "ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, price = EXCLUDED.price, " +
                    "category = EXCLUDED.category, description = EXCLUDED.description",
                    id, req.name().strip(), req.price(), req.category(), req.description() == null ? null : req.description().strip());
        return jdbc.queryForMap("SELECT id, name, price, category, description FROM product WHERE id = ?", id);
    }

    // ---- admin: stand-ins for the warehouse and the carrier ----
    @PostMapping("/admin/orders/{id}/ship")
    public OrderView ship(@PathVariable String id) { return OrderView.of(service.ship(id), null); }

    @PostMapping("/admin/orders/{id}/deliver")
    public OrderView deliver(@PathVariable String id, @RequestParam(defaultValue = "0") int daysAgo) {
        return OrderView.of(service.deliver(id, daysAgo), null);
    }

    // ---- errors ----
    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<Map<String, String>> notFound(NotFoundException e) { return err(404, "NOT_FOUND", e.getMessage()); }
    @ExceptionHandler(PolicyViolation.class)
    public ResponseEntity<Map<String, String>> policy(PolicyViolation e) { return err(422, e.code, e.getMessage()); }
    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<Map<String, String>> bad(BadRequestException e) { return err(400, "BAD_REQUEST", e.getMessage()); }
    @ExceptionHandler(ServiceUnavailableException.class)
    public ResponseEntity<Map<String, String>> unavailable(ServiceUnavailableException e) { return err(503, "SERVICE_UNAVAILABLE", e.getMessage()); }
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> invalid(MethodArgumentNotValidException e) {
        var f = e.getBindingResult().getFieldError();
        return err(400, "INVALID_REQUEST", f == null ? "invalid request" : f.getField() + ": " + f.getDefaultMessage());
    }

    private static ResponseEntity<Map<String, String>> err(int status, String code, String msg) {
        return ResponseEntity.status(status).body(Map.of("error", code, "message", msg));
    }
}
