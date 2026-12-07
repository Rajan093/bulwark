package com.platform.inventory;

import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = "inventory.strategy=optimistic")
class OptimisticStrategyIT extends ConcurrencyTestBase {}
