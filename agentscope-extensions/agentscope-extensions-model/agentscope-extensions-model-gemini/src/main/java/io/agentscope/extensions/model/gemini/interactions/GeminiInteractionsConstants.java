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
package io.agentscope.extensions.model.gemini.interactions;

/** Constants shared across the Gemini Interactions API adapter. */
public final class GeminiInteractionsConstants {

    /** SPI provider identifier and URI prefix ({@code gemini-interactions:<model>}). */
    public static final String PROVIDER_ID = "gemini-interactions";

    /** Default Gemini model name used when none is configured. */
    public static final String DEFAULT_MODEL = "gemini-2.5-flash";

    /**
     * {@code ThinkingBlock} metadata key holding ordered Interactions thought entries ({@code
     * List<Map<String, Object>>} with {@code "signature"} and optional {@code "summary"}).
     */
    public static final String METADATA_THOUGHTS = "gemini.interactions.thoughts";

    /** Key inside each {@link #METADATA_THOUGHTS} entry storing {@code ThoughtStep.signature}. */
    public static final String THOUGHT_SIGNATURE_KEY = "signature";

    /**
     * Optional key inside each {@link #METADATA_THOUGHTS} entry storing joined summary text from
     * {@code ThoughtStep.summary}.
     */
    public static final String THOUGHT_SUMMARY_KEY = "summary";

    /** Response metadata key recording the interaction identifier returned by the API. */
    public static final String METADATA_INTERACTION_ID = "gemini.interactions.id";

    /** Response metadata key recording the terminal or latest interaction status. */
    public static final String METADATA_STATUS = "gemini.interactions.status";

    /** Response metadata key recording the creation timestamp returned by the API. */
    public static final String METADATA_CREATED = "gemini.interactions.created";

    /** Response metadata key recording the last-updated timestamp returned by the API. */
    public static final String METADATA_UPDATED = "gemini.interactions.updated";

    /** Response metadata key recording the service tier returned by the API. */
    public static final String METADATA_SERVICE_TIER = "gemini.interactions.service_tier";

    /**
     * Response metadata key recording {@code continuation_token} when the API returns {@code
     * REQUIRES_CONTINUATION}.
     */
    public static final String METADATA_CONTINUATION_TOKEN =
            "gemini.interactions.continuation_token";

    private GeminiInteractionsConstants() {}
}
