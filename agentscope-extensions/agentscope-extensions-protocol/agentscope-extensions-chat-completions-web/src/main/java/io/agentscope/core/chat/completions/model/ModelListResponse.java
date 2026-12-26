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
package io.agentscope.core.chat.completions.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * Response payload for the OpenAI-compatible models list endpoint.
 *
 * <p>Example:
 *
 * <pre>{@code
 * {
 *   "object": "list",
 *   "data": [
 *     {
 *       "id": "qwen-max",
 *       "object": "model",
 *       "created": 0,
 *       "owned_by": "agentscope"
 *     }
 *   ]
 * }
 * }</pre>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ModelListResponse {

    private String object = "list";

    private List<ModelInfo> data;

    /** Default constructor for deserialization. */
    public ModelListResponse() {}

    /**
     * Creates a models list response.
     *
     * @param data Models exposed by the endpoint
     */
    public ModelListResponse(List<ModelInfo> data) {
        this.data = data;
    }

    public String getObject() {
        return object;
    }

    public void setObject(String object) {
        this.object = object;
    }

    public List<ModelInfo> getData() {
        return data;
    }

    public void setData(List<ModelInfo> data) {
        this.data = data;
    }
}
