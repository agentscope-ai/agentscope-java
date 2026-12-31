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
package io.agentscope.core.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder;
import java.util.Objects;

/**
 * Immutable explicit input-prefix caching configuration for {@link GenerateOptions}.
 *
 * <p>Controls provider-level explicit caching options across compatible endpoints (OpenAI
 * compatible Chat Completions, OpenAI compatible Responses, and Anthropic compatible Messages):
 *
 * <ul>
 *   <li>{@code autoCache = true}: Enables automatic explicit caching by placing an automatic
 *       breakpoint at the end of the input (together with any manual breakpoints on messages or
 *       content blocks).
 *   <li>{@code autoCache = false}: Uses manual breakpoints only without placing an automatic
 *       breakpoint at the end of the input.
 *   <li>{@code ttl}: Optional cache lifetime ({@link PromptCacheTtl#FIVE_MINUTES} or {@link
 *       PromptCacheTtl#ONE_HOUR}); when {@code null}, the provider default ({@code 5m}) applies.
 * </ul>
 *
 * <p>All fields are optional and nullable so per-request configurations merge cleanly with
 * model-level defaults via {@link #mergeConfigs(PromptCacheConfig, PromptCacheConfig)}.
 */
@JsonDeserialize(builder = PromptCacheConfig.Builder.class)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class PromptCacheConfig {

    private final Boolean autoCache;
    private final PromptCacheTtl ttl;

    private PromptCacheConfig(Builder builder) {
        this.autoCache = builder.autoCache;
        this.ttl = builder.ttl;
    }

    /**
     * Creates a configuration enabling automatic explicit caching at the end of input with the
     * provider's default TTL ({@code 5m}).
     *
     * @return a new {@link PromptCacheConfig} with {@code autoCache = true}
     */
    public static PromptCacheConfig autoCache() {
        return builder().autoCache(true).build();
    }

    /**
     * Creates a configuration enabling automatic explicit caching at the end of input with the
     * specified TTL.
     *
     * @param ttl the TTL tier, or {@code null} for the provider default
     * @return a new {@link PromptCacheConfig} with {@code autoCache = true} and {@code ttl}
     */
    public static PromptCacheConfig autoCache(PromptCacheTtl ttl) {
        return builder().autoCache(true).ttl(ttl).build();
    }

    /**
     * Creates a configuration disabling the automatic end-of-input breakpoint so only manual
     * breakpoints on messages or content blocks take effect.
     *
     * @return a new {@link PromptCacheConfig} with {@code autoCache = false}
     */
    public static PromptCacheConfig manualOnly() {
        return builder().autoCache(false).build();
    }

    /**
     * Creates a configuration for manual breakpoints only with the specified TTL.
     *
     * @param ttl the TTL tier, or {@code null} for the provider default
     * @return a new {@link PromptCacheConfig} with {@code autoCache = false} and {@code ttl}
     */
    public static PromptCacheConfig manualOnly(PromptCacheTtl ttl) {
        return builder().autoCache(false).ttl(ttl).build();
    }

    /**
     * Creates a new builder for {@link PromptCacheConfig}.
     *
     * @return a new {@link Builder} instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Gets whether automatic end-of-input caching is enabled.
     *
     * @return {@code true} for auto-cache, {@code false} for manual-only, or {@code null} if unset
     */
    public Boolean getAutoCache() {
        return autoCache;
    }

    /**
     * Gets the configured cache TTL tier.
     *
     * @return the TTL tier, or {@code null} if unset (provider default)
     */
    public PromptCacheTtl getTtl() {
        return ttl;
    }

    /**
     * Returns whether both {@code autoCache} and {@code ttl} are unset.
     *
     * @return {@code true} when no fields are configured
     */
    @JsonIgnore
    public boolean isEmpty() {
        return autoCache == null && ttl == null;
    }

    /**
     * Merges two {@link PromptCacheConfig} instances, with {@code primary} taking precedence for
     * each non-null field.
     *
     * @param primary primary configuration (higher priority), may be {@code null}
     * @param fallback fallback configuration (lower priority), may be {@code null}
     * @return merged configuration, or {@code null} if both are {@code null}
     */
    public static PromptCacheConfig mergeConfigs(
            PromptCacheConfig primary, PromptCacheConfig fallback) {
        if (primary == null) {
            return fallback;
        }
        if (fallback == null) {
            return primary;
        }
        return builder()
                .autoCache(primary.autoCache != null ? primary.autoCache : fallback.autoCache)
                .ttl(primary.ttl != null ? primary.ttl : fallback.ttl)
                .build();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof PromptCacheConfig other)) {
            return false;
        }
        return Objects.equals(autoCache, other.autoCache) && ttl == other.ttl;
    }

    @Override
    public int hashCode() {
        return Objects.hash(autoCache, ttl);
    }

    @Override
    public String toString() {
        return "PromptCacheConfig{" + "autoCache=" + autoCache + ", ttl=" + ttl + '}';
    }

    /** Builder for {@link PromptCacheConfig}. */
    @JsonPOJOBuilder(withPrefix = "")
    public static class Builder {

        private Boolean autoCache;
        private PromptCacheTtl ttl;

        /**
         * Sets whether automatic caching at the end of input is enabled.
         *
         * @param autoCache {@code true} for auto-cache, {@code false} for manual-only, or {@code
         *     null} to leave unset
         * @return this builder instance
         */
        public Builder autoCache(Boolean autoCache) {
            this.autoCache = autoCache;
            return this;
        }

        /**
         * Sets the cache TTL tier.
         *
         * @param ttl the cache TTL tier, or {@code null} to use the provider default
         * @return this builder instance
         */
        public Builder ttl(PromptCacheTtl ttl) {
            this.ttl = ttl;
            return this;
        }

        /**
         * Builds a new {@link PromptCacheConfig} instance.
         *
         * @return a new {@link PromptCacheConfig}
         */
        public PromptCacheConfig build() {
            return new PromptCacheConfig(this);
        }
    }
}
