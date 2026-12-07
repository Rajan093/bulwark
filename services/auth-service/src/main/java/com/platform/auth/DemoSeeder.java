package com.platform.auth;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Fixed demo identities so demos, load tests and the agent eval always have known users. Password for all: password123 */
@Component
@ConditionalOnProperty(name = "auth.seed-demo", havingValue = "true")
public class DemoSeeder implements ApplicationRunner {
    private final AuthService auth;
    public DemoSeeder(AuthService auth) { this.auth = auth; }

    @Override
    public void run(ApplicationArguments args) {
        auth.createUser("u-admin", "admin@shop.test", "password123", "ecommerce", "ADMIN");
        auth.createUser("u-alice", "alice@shop.test", "password123", "ecommerce", "CUSTOMER");
        auth.createUser("u-bob", "bob@shop.test", "password123", "ecommerce", "CUSTOMER");
    }
}
