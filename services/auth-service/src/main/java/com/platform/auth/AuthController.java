package com.platform.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
public class AuthController {
    public record SignupRequest(@Email @NotBlank String email, @Size(min = 8, max = 72) String password, @NotBlank String clientId) {}
    public record LoginRequest(@NotBlank String email, @NotBlank String password, @NotBlank String clientId) {}
    public record RefreshRequest(@NotBlank String refreshToken) {}

    private final AuthService service;
    private final KeyService keys;
    public AuthController(AuthService service, KeyService keys) { this.service = service; this.keys = keys; }

    @PostMapping("/auth/signup")
    public ResponseEntity<AuthService.Tokens> signup(@Valid @RequestBody SignupRequest r) {
        return ResponseEntity.status(201).body(service.signup(r.email(), r.password(), r.clientId()));
    }

    @PostMapping("/auth/login")
    public AuthService.Tokens login(@Valid @RequestBody LoginRequest r) { return service.login(r.email(), r.password(), r.clientId()); }

    @PostMapping("/auth/refresh")
    public AuthService.Tokens refresh(@Valid @RequestBody RefreshRequest r) { return service.refresh(r.refreshToken()); }

    @PostMapping("/auth/logout")
    public ResponseEntity<Void> logout(@Valid @RequestBody RefreshRequest r) { service.logout(r.refreshToken()); return ResponseEntity.noContent().build(); }

    /** Public keys. Gateway and services fetch this to verify token signatures. */
    @GetMapping("/.well-known/jwks.json")
    public Map<String, Object> jwks() { return keys.jwks(); }

    @ExceptionHandler(AuthException.class)
    public ResponseEntity<Map<String, String>> handle(AuthException e) {
        return ResponseEntity.status(e.status).body(Map.of("error", e.code, "message", e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> invalid(MethodArgumentNotValidException e) {
        return ResponseEntity.badRequest().body(Map.of("error", "INVALID_REQUEST", "message", "check email, password (8-72 chars) and clientId"));
    }
}
