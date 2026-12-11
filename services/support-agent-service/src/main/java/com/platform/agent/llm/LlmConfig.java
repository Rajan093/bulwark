package com.platform.agent.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

@Configuration
public class LlmConfig {
    @Bean
    LlmClient llmClient(@Value("${agent.llm.chain}") String chain,
                        @Value("${agent.llm.ollama.base-url}") String ollamaUrl,
                        @Value("${agent.llm.ollama.model}") String ollamaModel,
                        @Value("${agent.llm.ollama.timeout-seconds}") int ollamaTimeout,
                        @Value("${agent.llm.ollama.num-ctx:16384}") int ollamaNumCtx,
                        ObjectMapper mapper) {
        List<LlmClient> providers = new ArrayList<>();
        for (String name : chain.split(",")) {
            switch (name.trim()) {
                case "ollama" -> providers.add(new OllamaClient(ollamaUrl, ollamaModel, ollamaTimeout, ollamaNumCtx, mapper));
                case "scripted" -> providers.add(new ScriptedLlm(mapper));
                case "" -> { }
                default -> throw new IllegalArgumentException("unknown llm provider '" + name + "' (use ollama, scripted)");
            }
        }
        return new FallbackLlm(providers);
    }
}
