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
package io.agentscope.extensions.model.openai.compat.volcengine;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.agentscope.extensions.model.openai.dto.OpenAIInputAudio;

/**
 * Ark-specific audio input payload adding a remote {@code url} alongside the inherited
 * {@code data}/{@code format}. Kept as a subclass so the shared {@link OpenAIInputAudio} DTO is
 * untouched; Jackson serializes the runtime type through the base-typed content-part setter.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ArkInputAudio extends OpenAIInputAudio {

    @JsonProperty("url")
    private String url;

    public ArkInputAudio() {}

    public ArkInputAudio(String data, String format) {
        super(data, format);
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }
}
