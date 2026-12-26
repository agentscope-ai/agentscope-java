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
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A single model entry in the OpenAI-compatible models list response.
 *
 * <p>Example:
 *
 * <pre>{@code
 * {
 *   "id": "qwen-max",
 *   "object": "model",
 *   "created": 0,
 *   "owned_by": "agentscope"
 * }
 * }</pre>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ModelInfo {

    /**
     * Stable value used for {@link #getCreated()}. AgentScope does not track when a model was
     * created, so the Unix epoch marks an unknown creation time and keeps responses deterministic.
     */
    public static final long DEFAULT_CREATED = 0L;

    /** Default owner of models exposed by AgentScope. */
    public static final String DEFAULT_OWNED_BY = "agentscope";

    private String id;

    private String object = "model";

    private long created = DEFAULT_CREATED;

    @JsonProperty("owned_by")
    private String ownedBy = DEFAULT_OWNED_BY;

    /** Default constructor for deserialization. */
    public ModelInfo() {}

    /**
     * Creates a model entry with default object type, creation timestamp and owner.
     *
     * @param id Model identifier
     */
    public ModelInfo(String id) {
        this.id = id;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getObject() {
        return object;
    }

    public void setObject(String object) {
        this.object = object;
    }

    public long getCreated() {
        return created;
    }

    public void setCreated(long created) {
        this.created = created;
    }

    public String getOwnedBy() {
        return ownedBy;
    }

    public void setOwnedBy(String ownedBy) {
        this.ownedBy = ownedBy;
    }
}
