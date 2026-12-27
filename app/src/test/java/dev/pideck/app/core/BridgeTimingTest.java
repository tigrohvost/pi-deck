package dev.pideck.app.core;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class BridgeTimingTest {
    private static String marker(String type, String timestamp) throws Exception {
        JSONObject event = new JSONObject().put("schemaVersion", 1).put("sequence", 17)
                .put("bridgeInstanceId", "private-bridge").put("sessionId", "private-session")
                .put("operationId", JSONObject.NULL).put("type", type).put("timestamp", timestamp)
                .put("payload", new JSONObject().put("toolName", "private-tool").put("args", "private-data"));
        return BridgeEvent.parse(event).timingMarker();
    }

    @Test public void onlyExportsPhaseAndNumericBridgeTime() throws Exception {
        String at = "1970-01-01T00:00:01.987654Z";
        for (String type : new String[]{"TURN_STARTED", "TOOL_CALL_STARTED", "TOOL_CALL_COMPLETED",
                "MODEL_OUTPUT_DELTA", "TURN_COMPLETED"}) {
            assertEquals(type + " 1987", marker(type, at));
        }
        assertNull(marker("DIAGNOSTIC", at));
        assertNull(marker("SESSION_CREATED", at));
    }

    @Test public void malformedTimestampDoesNotLeakOrInterruptTurn() throws Exception {
        assertNull(marker("TURN_COMPLETED", "2026-12-01T00:00:00Z\nprivate"));
        assertNull(marker("TURN_COMPLETED", "+999999999-12-31T23:59:59Z"));
    }
}
