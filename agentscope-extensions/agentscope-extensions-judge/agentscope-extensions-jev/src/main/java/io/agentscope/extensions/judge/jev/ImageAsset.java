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

package io.agentscope.extensions.judge.jev;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * An inline PNG or JPEG image. Use {@link #fromBytes} for raw file contents.
 *
 * @param format lowercase png, jpg or jpeg
 * @param dataBase64 standard Base64 without a data URI prefix
 */
public record ImageAsset(String format, @JsonProperty("data_base64") String dataBase64) {

    private static final Pattern BASE64 = Pattern.compile("[A-Za-z0-9+/]++={0,2}");

    public ImageAsset {
        if (!"png".equals(format) && !"jpg".equals(format) && !"jpeg".equals(format)) {
            throw new IllegalArgumentException("image format must be png, jpg or jpeg");
        }
        if (dataBase64 == null
                || dataBase64.length() % 4 != 0
                || !BASE64.matcher(dataBase64).matches()) {
            throw new IllegalArgumentException(
                    "expected padded Base64 image data without a data URI prefix");
        }
    }

    /** Encodes a file once for reuse across requests or retries. */
    public static ImageAsset fromBytes(String format, byte[] bytes) {
        return new ImageAsset(format, Base64.getEncoder().encodeToString(bytes));
    }

    /** The System One asset type. */
    @JsonProperty(value = "type", access = JsonProperty.Access.READ_ONLY)
    public String type() {
        return "image";
    }

    @Override
    public String toString() {
        return "ImageAsset[format=" + format + ", dataBase64=<redacted>]";
    }
}
