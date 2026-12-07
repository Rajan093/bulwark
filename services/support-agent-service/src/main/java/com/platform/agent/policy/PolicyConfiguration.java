package com.platform.agent.policy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;

@Configuration
public class PolicyConfiguration {
    @Bean
    PolicyConfig policyConfig(@Value("${agent.policy-dir}") String dir) {
        return PolicyConfig.load(Path.of(dir, "policy-config.yaml"));
    }
}
