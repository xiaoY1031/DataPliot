package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

public final class UncertainTrialCli {
    public static void main(String[] args) throws Exception {
        Map<String, String> options = new LinkedHashMap<>();
        for (String arg : args) {
            if (!arg.startsWith("--") || !arg.contains("=")) throw new IllegalArgumentException("Use --name=value");
            String[] pair = arg.substring(2).split("=", 2);
            if (options.put(pair[0], pair[1]) != null) throw new IllegalArgumentException("Duplicate option");
        }
        if (!options.keySet().stream().allMatch(java.util.Set.of("run", "action", "trial", "attempt", "reason", "confirm-duplicate-cost")::contains)) throw new IllegalArgumentException("Unknown option");
        if (!options.containsKey("run") || !options.containsKey("action")) throw new IllegalArgumentException("run and action required");
        var mapper = new ObjectMapper(); var manager = new UncertainTrialManager(Path.of(options.get("run")), mapper);
        var attempts = new AttemptManager(Path.of(options.get("run")), mapper);
        Object result = switch (options.get("action")) {
            case "list" -> manager.list();
            case "report" -> manager.summary();
            case "show" -> manager.detail(options.get("trial"));
            case "ABANDON", "RETRY_NEW_ATTEMPT" -> manager.decide(options.get("trial"), options.get("action"), options.get("reason"), "true".equals(options.get("confirm-duplicate-cost")));
            case "list-attempts" -> attempts.list();
            case "show-attempt" -> attempts.detail(options.get("attempt"));
            case "execute-attempt" -> attempts.execute(options.get("attempt"));
            case "abandon-attempt" -> attempts.abandon(options.get("attempt"), options.get("reason"));
            default -> throw new IllegalArgumentException("Unknown action");
        };
        System.out.println(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }
}
