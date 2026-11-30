package com.example.harness.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonTruncatorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final JsonTruncator truncator = new JsonTruncator(objectMapper);

    @Test
    void truncatesLargeArrayAndStaysValidJson() throws Exception {
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode rows = root.putArray("rows");
        for (int i = 0; i < 10_000; i++) {
            ObjectNode row = rows.addObject();
            row.put("id", i);
            row.put("name", "店铺-" + i);
        }
        root.put("rowCount", 10_000);

        JsonNode out = truncator.truncate(root, 64 * 1024);

        // 仍是合法 JSON
        assertNotNull(objectMapper.readTree(out.toString()));
        assertTrue(out.path("rows").size() < 10_000);
    }

    @Test
    void truncatesTextWithMarker() {
        String longText = "x".repeat(100_000);
        String out = truncator.truncateText(longText, 1024);
        assertTrue(out.endsWith("[已截断]"));
        assertTrue(out.length() < longText.length());
    }

    @Test
    void leavesSmallContentUntouched() {
        String text = "简短内容";
        assertEquals(text, truncator.truncateText(text, 1024));
    }
}
