/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ToolDescriptionProviderTest {

    static class DescribedTools implements ToolDescriptionProvider {

        @Tool(name = "alpha", description = "annotation alpha")
        public String alpha() {
            return "alpha";
        }

        @Tool(name = "beta", description = "annotation beta")
        public String beta() {
            return "beta";
        }

        @Override
        public String getToolDescription(String toolName, String annotationDescription) {
            if ("alpha".equals(toolName)) {
                return "configured alpha";
            }
            return annotationDescription;
        }
    }

    static class BlankDescriptionTools implements ToolDescriptionProvider {

        @Tool(name = "gamma", description = "annotation gamma")
        public String gamma() {
            return "gamma";
        }

        @Override
        public String getToolDescription(String toolName, String annotationDescription) {
            return " ";
        }
    }

    @Test
    void overridesAnnotatedDescriptionOnlyWhenProvided() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new DescribedTools());

        assertEquals("configured alpha", toolkit.getTool("alpha").getDescription());
        assertEquals("annotation beta", toolkit.getTool("beta").getDescription());
    }

    @Test
    void blankDescriptionKeepsAnnotationValue() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new BlankDescriptionTools());

        assertEquals("annotation gamma", toolkit.getTool("gamma").getDescription());
    }
}
