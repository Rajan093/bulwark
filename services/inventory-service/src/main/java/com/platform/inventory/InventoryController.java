package com.platform.inventory;

import com.platform.inventory.Exceptions.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/inventory")
public class InventoryController {
    public record ItemDto(@NotBlank String productId, @Min(1) int quantity) {}
    public record ReserveRequest(@NotBlank String orderId, @NotEmpty List<@Valid ItemDto> items) {}
    public record StockRequest(@Min(0) int available) {}

    private final InventoryService service;
    public InventoryController(InventoryService service) { this.service = service; }

    @PostMapping("/reservations")
    public Map<String, String> reserve(@Valid @RequestBody ReserveRequest req) {
        service.reserve(req.orderId(),
            req.items().stream().map(i -> new InventoryService.Item(i.productId(), i.quantity())).toList());
        return Map.of("orderId", req.orderId(), "status", "RESERVED");
    }

    @PostMapping("/reservations/{orderId}/release")
    public Map<String, String> release(@PathVariable String orderId) {
        service.release(orderId);
        return Map.of("orderId", orderId, "status", "RELEASED");
    }

    @PostMapping("/reservations/{orderId}/commit")
    public Map<String, String> commit(@PathVariable String orderId) {
        service.commit(orderId);
        return Map.of("orderId", orderId, "status", "COMMITTED");
    }

    @PutMapping("/stock/{productId}")
    public Map<String, Object> setStock(@PathVariable String productId, @Valid @RequestBody StockRequest req) {
        service.setStock(productId, req.available());
        return Map.of("productId", productId, "available", req.available());
    }

    /** Read-only list; the gateway exposes exactly this (GET /api/stock) and nothing else from this service. */
    @GetMapping("/stock")
    public List<Map<String, Object>> allStock() { return service.allStock(); }

    @GetMapping("/stock/{productId}")
    public Map<String, Object> getStock(@PathVariable String productId) {
        return Map.of("productId", productId, "available", service.getStock(productId));
    }

    @ExceptionHandler(InsufficientStockException.class)
    public ResponseEntity<Map<String, String>> insufficient(InsufficientStockException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(Map.of("error", "INSUFFICIENT_STOCK", "productId", e.productId));
    }

    @ExceptionHandler(ReservationConflictException.class)
    public ResponseEntity<Map<String, String>> conflict(ReservationConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "RESERVATION_CONFLICT", "message", e.getMessage()));
    }

    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<Map<String, String>> notFound(NotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "NOT_FOUND", "message", e.getMessage()));
    }
}
