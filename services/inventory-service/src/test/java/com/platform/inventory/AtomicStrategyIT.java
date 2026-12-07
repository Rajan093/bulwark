package com.platform.inventory;

import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = "inventory.strategy=atomic")
class AtomicStrategyIT extends ConcurrencyTestBase {}
