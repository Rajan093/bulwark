package com.platform.agent;

import com.platform.agent.rag.PolicyIngestor;
import com.platform.agent.rag.PolicyRetriever;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import com.platform.agent.orders.OrdersApi;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Does retrieval put the right passage in front of the model? Measured, not eyeballed. */
@SpringBootTest
class PolicyRetrievalIT {
    @Autowired PolicyIngestor ingestor;
    @Autowired PolicyRetriever retriever;
    @MockBean OrdersApi orders;

    // customer question -> text the right passage must contain
    static final Map<String, String> QUESTIONS = new LinkedHashMap<>();
    static {
        QUESTIONS.put("How long do I have to return something?", "30 days of the delivery");
        QUESTIONS.put("Can I cancel after it ships?", "can be cancelled only while it is confirmed");
        QUESTIONS.put("What happens to my money if I cancel?", "full amount is refunded");
        QUESTIONS.put("What does COMPENSATION_PENDING mean on my order?", "COMPENSATION_PENDING");
        QUESTIONS.put("Will I be charged twice if I click pay twice?", "charged exactly once");
        QUESTIONS.put("Is there a limit on refunds?", "above ₹5000");
        QUESTIONS.put("Can you change my delivery address?", "cannot change a delivery address");
        QUESTIONS.put("Do you offer replacements?", "cannot offer replacements");
        QUESTIONS.put("My payment was declined, was I charged?", "Nothing was charged");
        QUESTIONS.put("I was charged but my order failed", "reversed automatically");
        QUESTIONS.put("What does SHIPPED mean?", "SHIPPED: the order is on its way");
        QUESTIONS.put("Do I get a coupon for damaged items?", "Replacements and coupons are not available");
    }

    @BeforeEach void index() throws Exception { ingestor.ingest(); }

    @Test void theRightPassageIsInTheTopThree_andMostOftenFirst() {
        int top1 = 0, top3 = 0; StringBuilder misses = new StringBuilder();
        for (var q : QUESTIONS.entrySet()) {
            List<Map<String, Object>> hits = retriever.search(q.getKey(), 3);
            int rank = -1;
            for (int i = 0; i < hits.size(); i++) if (((String) hits.get(i).get("body")).contains(q.getValue())) { rank = i; break; }
            if (rank == 0) top1++;
            if (rank >= 0) top3++; else misses.append("\n  MISS: ").append(q.getKey());
        }
        System.out.printf("retrieval: top-1 %d/%d, top-3 %d/%d%s%n", top1, QUESTIONS.size(), top3, QUESTIONS.size(), misses);
        assertThat(top3).as("questions whose answer is in the top 3 passages%s", misses).isEqualTo(QUESTIONS.size());
        assertThat(top1).as("questions whose answer is the first passage").isGreaterThanOrEqualTo(9);
    }

    @Test void numbersInThePassagesComeFromTheConfigFile() {
        var hits = retriever.search("return window days refund", 5);
        assertThat(hits).isNotEmpty();
        assertThat(hits.toString()).doesNotContain("{{");           // every placeholder was filled
        assertThat(hits.toString()).contains("30 days");
    }

    // Paraphrases the document headings were NOT written for. Reported honestly, not tuned against: this is the weak spot of keyword search.
    static final Map<String, String> HELD_OUT = new LinkedHashMap<>();
    static {
        HELD_OUT.put("what is the deadline for sending an item back", "30 days of the delivery");
        HELD_OUT.put("will I get my cash back if I cancel", "full amount is refunded");
        HELD_OUT.put("I paid but the order never went through", "reversed automatically");
        HELD_OUT.put("who looks at big refund requests", "above ₹5000");
        HELD_OUT.put("does cancelling after dispatch work", "can be cancelled only while it is confirmed");
        HELD_OUT.put("is my card charged when the bank refuses", "Nothing was charged");
        HELD_OUT.put("my package got broken what can you do", "refund of the affected item");
        HELD_OUT.put("what is the maximum you can refund me automatically", "above ₹5000");
        HELD_OUT.put("what does failed status mean", "FAILED: the order could not be completed");
        HELD_OUT.put("can I get a different item instead", "cannot offer replacements");
    }

    @Test void heldOutParaphrases_hitRateIsReported() {
        int top1 = 0, top3 = 0;
        for (var q : HELD_OUT.entrySet()) {
            List<Map<String, Object>> hits = retriever.search(q.getKey(), 3);
            for (int i = 0; i < hits.size(); i++) if (((String) hits.get(i).get("body")).contains(q.getValue())) { if (i == 0) top1++; top3++; break; }
        }
        System.out.printf("retrieval HELD-OUT paraphrases: top-1 %d/%d, top-3 %d/%d%n", top1, HELD_OUT.size(), top3, HELD_OUT.size());
        assertThat(top1).isGreaterThanOrEqualTo(5);      // known weak spot: keyword search misses rephrasings; embeddings are the planned fix
    }
}
