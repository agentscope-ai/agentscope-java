/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A tool parameter may be declared as an immutable value object: private final fields, getters, and
 * a single constructor that takes every field. The generated schema describes that shape, so the
 * agent sends {@code {"city": ..., "days": ...}}; the parameter must then reach the method as an
 * instance of the declared type.
 *
 * <p>Immutable types have no no-argument constructor, so binding depends on the JSON codec being
 * able to read the constructor parameter names.
 */
class ImmutablePojoParamTest {

    /** Immutable value object, the common shape produced by hand or by Lombok {@code @Value}. */
    static class Trip {
        private final String city;
        private final int days;

        public Trip(String city, int days) {
            this.city = city;
            this.days = days;
        }

        public String getCity() {
            return city;
        }

        public int getDays() {
            return days;
        }
    }

    /** Tool accepting the immutable value object. */
    static class TripTool {

        String observedCity;
        int observedDays;

        @Tool(name = "plan_trip", description = "Plan a trip")
        public String plan(
                @ToolParam(name = "trip", description = "Destination and duration") Trip trip) {
            this.observedCity = trip.getCity();
            this.observedDays = trip.getDays();
            return observedCity + "/" + observedDays;
        }
    }

    @Test
    void immutableValueObjectParameterReachesTheMethod() {
        TripTool tool = new TripTool();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tool);

        // The schema advertises the properties of the declared type, so the agent can fill them.
        Map<String, Object> schema = toolkit.getTool("plan_trip").getParameters();
        assertEquals("object", schema.get("type"), String.valueOf(schema));
        assertTrue(String.valueOf(schema).contains("city"), String.valueOf(schema));
        assertTrue(String.valueOf(schema).contains("days"), String.valueOf(schema));

        Map<String, Object> input = new HashMap<>();
        input.put("trip", Map.of("city", "Kyoto", "days", 3));

        ToolResultBlock result = invoke(toolkit, input);

        assertNotNull(result);
        assertEquals(ToolResultState.RUNNING, result.getState(), describe(result));
        assertEquals("Kyoto", tool.observedCity, describe(result));
        assertEquals(3, tool.observedDays, describe(result));
    }

    private static ToolResultBlock invoke(Toolkit toolkit, Map<String, Object> input) {
        ToolUseBlock use =
                ToolUseBlock.builder()
                        .id("call-1")
                        .name("plan_trip")
                        .input(new HashMap<>(input))
                        .build();
        return toolkit.callTool(
                        ToolCallParam.builder()
                                .toolUseBlock(use)
                                .input(new HashMap<>(input))
                                .build())
                .block(Duration.ofSeconds(10));
    }

    private static String describe(ToolResultBlock result) {
        if (result == null) {
            return "<no result>";
        }
        StringBuilder text = new StringBuilder("state=").append(result.getState());
        for (var block : result.getOutput()) {
            if (block instanceof TextBlock textBlock) {
                text.append(" output=").append(textBlock.getText());
            }
        }
        return text.toString();
    }
}
