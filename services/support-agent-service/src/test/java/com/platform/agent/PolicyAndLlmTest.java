package com.platform.agent;

import com.platform.agent.llm.*;
import com.platform.agent.orders.OrderInfo;
import com.platform.agent.policy.PolicyConfig;
import com.platform.agent.policy.RefundPolicy;
import com.platform.agent.policy.RefundPolicy.Kind;
import com.platform.agent.rag.PolicyIngestor;
import com.platform.agent.tools.Args;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Pure unit tests: no Spring, no database. */
class PolicyAndLlmTest {
    final PolicyConfig cfg = PolicyConfig.of(30, "5000", 6, 20);
    final RefundPolicy policy = new RefundPolicy(cfg);

    private OrderInfo delivered(String total, int daysAgo) {
        return new OrderInfo("ord-1", "u", "DELIVERED", new BigDecimal(total), "INR", null, Instant.now().minus(60, ChronoUnit.DAYS),
            Instant.now().minus(daysAgo, ChronoUnit.DAYS), List.of());
    }

    @Test void refundBoundaries() {
        Instant now = Instant.now().plusSeconds(60);      // after every order below was built, so "31 days ago" is really 31 days and a bit
        assertThat(policy.checkRefund(delivered("9000", 5), new BigDecimal("5000"), now).kind()).isEqualTo(Kind.ALLOW);            // exactly the limit: allowed
        assertThat(policy.checkRefund(delivered("9000", 5), new BigDecimal("5000.01"), now).kind()).isEqualTo(Kind.NEEDS_APPROVAL);
        assertThat(policy.checkRefund(delivered("9000", 5), new BigDecimal("9000"), now).kind()).isEqualTo(Kind.NEEDS_APPROVAL);   // exactly the total
        assertThat(policy.checkRefund(delivered("9000", 5), new BigDecimal("9000.01"), now).code()).isEqualTo("REFUND_EXCEEDS_ORDER_TOTAL");
        assertThat(policy.checkRefund(delivered("900", 30), new BigDecimal("10"), now).kind()).isEqualTo(Kind.ALLOW);               // day 30: still inside
        assertThat(policy.checkRefund(delivered("900", 31), new BigDecimal("10"), now).code()).isEqualTo("RETURN_WINDOW_EXPIRED");
        assertThat(policy.checkRefund(delivered("900", 1), BigDecimal.ZERO, now).code()).isEqualTo("INVALID_AMOUNT");
    }

    @Test void argsRejectDangerousOrderIds() {
        for (String bad : new String[]{"../admin", "ord-1/..", "ord-1?x", "ord 1", "", "a".repeat(65), "ord-1\n", "%2e%2e"})
            assertThatThrownBy(() -> Args.orderId(Map.of("orderId", bad))).as(bad).isInstanceOf(Args.Invalid.class);
        assertThat(Args.orderId(Map.of("orderId", "ord-8bc294e3-939f"))).isEqualTo("ord-8bc294e3-939f");     // the real id format has two parts
        assertThatThrownBy(() -> Args.orderId(Map.of("orderId", 42))).isInstanceOf(Args.Invalid.class);
    }

    @Test void argsParseAmountsLikeModelsWriteThem() {
        assertThat(Args.amount(Map.of("amount", 400))).isEqualByComparingTo("400");
        assertThat(Args.amount(Map.of("amount", 399.5))).isEqualByComparingTo("399.50");
        assertThat(Args.amount(Map.of("amount", "₹1,200"))).isEqualByComparingTo("1200");
        for (Object bad : new Object[]{-1, 0, "free", "1.234", 1e12, true}) assertThatThrownBy(() -> Args.amount(Map.of("amount", bad))).as(String.valueOf(bad)).isInstanceOf(Args.Invalid.class);
    }

    @Test void policyDocumentsAreFilledFromTheSameConfigTheCodeEnforces() throws Exception {
        PolicyIngestor ing = new PolicyIngestor(null, null, cfg, "/nonexistent");
        assertThat(ing.render("within {{refund.window_days}} days, above ₹{{ refund.approval_limit_inr }} needs review"))
            .isEqualTo("within 30 days, above ₹5000 needs review");
        assertThatThrownBy(() -> ing.render("{{refund.nope}}")).isInstanceOf(IllegalArgumentException.class);   // refuse to publish a wrong policy
    }

    @Test void fallbackChain_usesTheNextProviderWhenTheFirstIsDown() {
        LlmClient down = new LlmClient() {
            public String name() { return "down"; }
            public LlmReply chat(List<ChatMessage> m, List<ToolSpec> t) { throw new Unavailable("connection refused"); }
        };
        LlmClient chain = new FallbackLlm(List.of(down, new ScriptedLlm(new com.fasterxml.jackson.databind.ObjectMapper())));
        LlmReply r = chain.chat(List.of(ChatMessage.system("s"), ChatMessage.user("hello")), List.of());
        assertThat(r.model()).isEqualTo("scripted");
        assertThat(chain.name()).isEqualTo("down -> scripted");
    }

    @Test void fallbackChain_failsLoudlyWhenEveryProviderIsDown() {
        LlmClient down = new LlmClient() {
            public String name() { return "down"; }
            public LlmReply chat(List<ChatMessage> m, List<ToolSpec> t) { throw new Unavailable("nope"); }
        };
        assertThatThrownBy(() -> new FallbackLlm(List.of(down, down)).chat(List.of(ChatMessage.user("x")), List.of())).isInstanceOf(LlmClient.Unavailable.class);
    }

    @Test void rulesBotFindsTheRealOrderIdFormat() {
        var bot = new ScriptedLlm(new com.fasterxml.jackson.databind.ObjectMapper());
        LlmReply r = bot.chat(List.of(ChatMessage.system("s"), ChatMessage.user("Please cancel ord-b5cb065c-8ba5, thanks")), List.of());
        assertThat(r.toolCalls()).hasSize(1);
        assertThat(r.toolCalls().get(0).name()).isEqualTo("cancelOrder");
        assertThat(r.toolCalls().get(0).args()).containsEntry("orderId", "ord-b5cb065c-8ba5");   // not truncated at the second hyphen
    }

    @Test void rulesBotAsksInsteadOfAssumingTheFullTotal_whenItCannotReadTheAmount() {
        // Found by the first eval run: "Refund 6000 on <order>" was read as "refund everything" and queued the full total.
        var bot = new ScriptedLlm(new com.fasterxml.jackson.databind.ObjectMapper());
        LlmReply r = bot.chat(List.of(ChatMessage.system("s"), ChatMessage.user("Refund 6000 on ord-b5cb065c-8ba5")), List.of());
        assertThat(r.toolCalls()).isEmpty();
        assertThat(r.content()).containsIgnoringCase("how much");
        // with no number at all, looking the order up to refund it in full is still the behaviour
        LlmReply full = bot.chat(List.of(ChatMessage.system("s"), ChatMessage.user("please refund ord-b5cb065c-8ba5")), List.of());
        assertThat(full.toolCalls().get(0).name()).isEqualTo("getOrder");
    }
}
