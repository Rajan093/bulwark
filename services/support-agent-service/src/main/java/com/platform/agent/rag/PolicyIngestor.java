package com.platform.agent.rag;

import com.platform.agent.policy.PolicyConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Indexes policies/*.md at startup: fills {{placeholders}} from policy-config.yaml (the same file the code enforces from, so
 * the documents cannot contradict the rules), splits each file by "## " headings, and stores the chunks.
 * An unknown placeholder fails startup: better to refuse to boot than to publish a wrong policy.
 */
@Component
public class PolicyIngestor implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(PolicyIngestor.class);
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-z0-9_.]+)\\s*}}");

    private final JdbcTemplate jdbc; private final TransactionTemplate tx; private final PolicyConfig cfg; private final Path dir;

    public PolicyIngestor(JdbcTemplate jdbc, TransactionTemplate tx, PolicyConfig cfg, @Value("${agent.policy-dir}") String dir) {
        this.jdbc = jdbc; this.tx = tx; this.cfg = cfg; this.dir = Path.of(dir);
    }

    @Override public void run(ApplicationArguments args) throws IOException { ingest(); }

    public int ingest() throws IOException {
        List<Object[]> rows = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".md")).sorted().toList()) {
                String text = render(Files.readString(f));
                rows.addAll(chunks(f.getFileName().toString(), text));
            }
        }
        tx.executeWithoutResult(s -> {
            jdbc.update("DELETE FROM policy_chunk");
            jdbc.batchUpdate("INSERT INTO policy_chunk (source, heading, body) VALUES (?, ?, ?)", rows);
        });
        log.info("indexed {} policy chunks from {}", rows.size(), dir);
        return rows.size();
    }

    public String render(String template) {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(cfg.lookup(m.group(1))));
        m.appendTail(out);
        return out.toString();
    }

    static List<Object[]> chunks(String source, String text) {
        List<Object[]> out = new ArrayList<>();
        String title = source, heading = null;
        StringBuilder body = new StringBuilder();
        for (String line : text.split("\n")) {
            if (line.startsWith("# ")) { title = line.substring(2).trim(); continue; }
            if (line.startsWith("## ")) {
                if (heading != null && !body.toString().isBlank()) out.add(new Object[]{source, title + " / " + heading, body.toString().trim()});
                heading = line.substring(3).trim(); body.setLength(0);
            } else body.append(line).append('\n');
        }
        if (heading != null && !body.toString().isBlank()) out.add(new Object[]{source, title + " / " + heading, body.toString().trim()});
        return out;
    }
}
