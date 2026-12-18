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
package io.agentscope.spring.boot.agui.mvc;

import io.agentscope.core.agui.encoder.AguiEventEncoder;
import java.io.IOException;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpOutputMessage;
import org.springframework.http.MediaType;
import org.springframework.http.converter.AbstractHttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;

/**
 * Writes one AG-UI event as UTF-8 JSON into the SSE response without materializing the JSON string
 * or a UTF-8 byte array, delegating the wire format to {@link AguiEventEncoder}.
 *
 * <p>The caller-owned response stream is never closed. Registered ahead of the general JSON
 * converters by the AG-UI MVC auto-configuration.
 */
final class RawSseJsonHttpMessageConverter extends AbstractHttpMessageConverter<RawSseJson> {

    private final AguiEventEncoder encoder = new AguiEventEncoder();

    RawSseJsonHttpMessageConverter() {
        super(MediaType.APPLICATION_JSON);
    }

    @Override
    protected boolean supports(Class<?> clazz) {
        return RawSseJson.class.isAssignableFrom(clazz);
    }

    @Override
    protected RawSseJson readInternal(
            Class<? extends RawSseJson> clazz, HttpInputMessage inputMessage) {
        throw new HttpMessageNotReadableException("RawSseJson is write-only", inputMessage);
    }

    @Override
    protected void writeInternal(RawSseJson value, HttpOutputMessage outputMessage)
            throws IOException {
        encoder.writeTo(outputMessage.getBody(), value.event());
    }
}
