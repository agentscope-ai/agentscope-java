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
package io.agentscope.extensions.model.openai.compat.openrouter;

import static io.agentscope.core.model.ModelProviderSupport.trimToNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Typed OpenRouter routing and transform options.
 *
 * <p>Supply via {@link io.agentscope.core.model.ModelCreationContext.Builder#component(Class,
 * Object)} when resolving an {@code openrouter:<model>} id through {@link OpenRouterModelProvider},
 * or pass {@link #toBodyParams()} to {@link
 * io.agentscope.core.model.GenerateOptions.Builder#additionalBodyParams(Map)} for per-request
 * overrides.
 */
public final class OpenRouterOptions {

    /** OpenRouter prompt transform that compresses oversized contexts from the middle out. */
    public static final String TRANSFORM_MIDDLE_OUT = "middle-out";

    private final List<String> models;
    private final ProviderPreferences provider;
    private final List<String> transforms;

    private OpenRouterOptions(Builder builder) {
        this.models = copyNonBlankList(builder.models, "models");
        this.provider = builder.provider;
        this.transforms = copyNonBlankList(builder.transforms, "transforms");
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Returns a mutable builder initialized from this instance. */
    public Builder toBuilder() {
        return new Builder(this);
    }

    public List<String> getModels() {
        return models;
    }

    public ProviderPreferences getProvider() {
        return provider;
    }

    public List<String> getTransforms() {
        return transforms;
    }

    /**
     * Converts configured fields into OpenRouter top-level request body parameters.
     *
     * <p>An explicitly empty {@code transforms} list is preserved as {@code "transforms": []} while
     * a {@code null} list is omitted. Note that OpenRouter enables default middle-out compression
     * only on endpoints with 8k tokens or less and recommends {@code plugins: [{"id":
     * "context-compression", "enabled": false}]} to explicitly disable default compression.
     *
     * <p><b>Shallow merge warning:</b> {@link io.agentscope.core.model.GenerateOptions#mergeOptions}
     * replaces top-level {@code additionalBodyParams} keys instead of deep-merging nested objects.
     * Overriding {@code "provider"} replaces the entire object, so callers should derive overrides
     * via {@link #toBuilder()} and {@link ProviderPreferences#toBuilder()} to preserve every
     * constraint (such as {@code zdr} and {@code data_collection}). Also note that {@link
     * io.agentscope.extensions.model.openai.dto.OpenAIRequest} does not omit {@code null} values
     * inside {@code @JsonAnyGetter} maps, so passing {@code additionalBodyParam("provider", null)}
     * emits {@code "provider": null} instead of clearing defaults.
     */
    public Map<String, Object> toBodyParams() {
        Map<String, Object> params = new LinkedHashMap<>();
        if (models != null && !models.isEmpty()) {
            params.put("models", models);
        }
        if (provider != null) {
            Map<String, Object> providerMap = provider.toMap();
            if (!providerMap.isEmpty()) {
                params.put("provider", providerMap);
            }
        }
        if (transforms != null) {
            params.put("transforms", transforms);
        }
        return Collections.unmodifiableMap(params);
    }

    public static final class Builder {
        private List<String> models;
        private ProviderPreferences provider;
        private List<String> transforms;

        private Builder() {}

        private Builder(OpenRouterOptions source) {
            this.models = source.models;
            this.provider = source.provider;
            this.transforms = source.transforms;
        }

        /**
         * Sets fallback model IDs in OpenRouter format (for example {@code "openai/gpt-4o"},
         * without the {@code openrouter:} SPI prefix).
         *
         * <p>{@link io.agentscope.extensions.model.openai.OpenAIChatModel} always sends {@code
         * "model"} alongside top-level {@code "models"}. Follow OpenRouter's fallback ordering and
         * length rules, and note that response provenance currently uses the requested {@code
         * modelName} rather than {@code response.getModel()}; when a request falls back to another
         * model (or uses a dynamic router such as {@code openrouter/auto}), its {@code
         * reasoning_details} / {@code thought_signature} metadata may be tagged with the primary or
         * router model name.
         */
        public Builder models(List<String> models) {
            this.models = models;
            return this;
        }

        /** Sets OpenRouter provider routing preferences. */
        public Builder provider(ProviderPreferences provider) {
            this.provider = provider;
            return this;
        }

        /**
         * Sets OpenRouter prompt transforms (for example {@code List.of("middle-out")}). Pass an
         * empty list to preserve {@code "transforms": []} in the request body; to explicitly
         * disable default compression on OpenRouter's 8k-or-smaller endpoints, also consider {@code
         * plugins: [{"id": "context-compression", "enabled": false}]}.
         */
        public Builder transforms(List<String> transforms) {
            this.transforms = transforms;
            return this;
        }

        public OpenRouterOptions build() {
            return new OpenRouterOptions(this);
        }
    }

    /**
     * Typed representation of OpenRouter's {@code provider} routing object.
     *
     * @see <a href="https://openrouter.ai/docs/guides/routing/provider-selection">OpenRouter
     *     Provider Routing</a>
     */
    public static final class ProviderPreferences {

        public static final String DATA_COLLECTION_ALLOW = "allow";
        public static final String DATA_COLLECTION_DENY = "deny";
        public static final String SORT_PRICE = "price";
        public static final String SORT_THROUGHPUT = "throughput";
        public static final String SORT_LATENCY = "latency";

        private final List<String> order;
        private final Boolean allowFallbacks;
        private final Boolean requireParameters;
        private final String dataCollection;
        private final Boolean zdr;
        private final List<String> only;
        private final List<String> ignore;
        private final List<String> quantizations;
        private final String sort;
        private final MaxPrice maxPrice;

        private ProviderPreferences(Builder builder) {
            this.order = copyNonBlankList(builder.order, "provider.order");
            this.allowFallbacks = builder.allowFallbacks;
            this.requireParameters = builder.requireParameters;
            this.dataCollection = trimToNull(builder.dataCollection);
            this.zdr = builder.zdr;
            this.only = copyNonBlankList(builder.only, "provider.only");
            this.ignore = copyNonBlankList(builder.ignore, "provider.ignore");
            this.quantizations = copyNonBlankList(builder.quantizations, "provider.quantizations");
            this.sort = trimToNull(builder.sort);
            this.maxPrice = builder.maxPrice;
        }

        public static Builder builder() {
            return new Builder();
        }

        /** Returns a mutable builder initialized from this instance. */
        public Builder toBuilder() {
            return new Builder(this);
        }

        public List<String> getOrder() {
            return order;
        }

        public Boolean getAllowFallbacks() {
            return allowFallbacks;
        }

        public Boolean getRequireParameters() {
            return requireParameters;
        }

        public String getDataCollection() {
            return dataCollection;
        }

        public Boolean getZdr() {
            return zdr;
        }

        public List<String> getOnly() {
            return only;
        }

        public List<String> getIgnore() {
            return ignore;
        }

        public List<String> getQuantizations() {
            return quantizations;
        }

        public String getSort() {
            return sort;
        }

        public MaxPrice getMaxPrice() {
            return maxPrice;
        }

        /** Converts non-empty preferences into OpenRouter's JSON object structure. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            if (order != null && !order.isEmpty()) {
                map.put("order", order);
            }
            if (allowFallbacks != null) {
                map.put("allow_fallbacks", allowFallbacks);
            }
            if (requireParameters != null) {
                map.put("require_parameters", requireParameters);
            }
            if (dataCollection != null) {
                map.put("data_collection", dataCollection);
            }
            if (zdr != null) {
                map.put("zdr", zdr);
            }
            if (only != null && !only.isEmpty()) {
                map.put("only", only);
            }
            if (ignore != null && !ignore.isEmpty()) {
                map.put("ignore", ignore);
            }
            if (quantizations != null && !quantizations.isEmpty()) {
                map.put("quantizations", quantizations);
            }
            if (sort != null) {
                map.put("sort", sort);
            }
            if (maxPrice != null) {
                Map<String, Object> maxPriceMap = maxPrice.toMap();
                if (!maxPriceMap.isEmpty()) {
                    map.put("max_price", maxPriceMap);
                }
            }
            return Collections.unmodifiableMap(map);
        }

        public static final class Builder {
            private List<String> order;
            private Boolean allowFallbacks;
            private Boolean requireParameters;
            private String dataCollection;
            private Boolean zdr;
            private List<String> only;
            private List<String> ignore;
            private List<String> quantizations;
            private String sort;
            private MaxPrice maxPrice;

            private Builder() {}

            private Builder(ProviderPreferences source) {
                this.order = source.order;
                this.allowFallbacks = source.allowFallbacks;
                this.requireParameters = source.requireParameters;
                this.dataCollection = source.dataCollection;
                this.zdr = source.zdr;
                this.only = source.only;
                this.ignore = source.ignore;
                this.quantizations = source.quantizations;
                this.sort = source.sort;
                this.maxPrice = source.maxPrice;
            }

            public Builder order(List<String> order) {
                this.order = order;
                return this;
            }

            public Builder allowFallbacks(Boolean allowFallbacks) {
                this.allowFallbacks = allowFallbacks;
                return this;
            }

            public Builder requireParameters(Boolean requireParameters) {
                this.requireParameters = requireParameters;
                return this;
            }

            /**
             * Sets {@code provider.data_collection} (for example {@code "allow"} or {@code
             * "deny"}). Blank strings are treated as unset and omitted; unknown non-blank values
             * are passed through for forward compatibility.
             */
            public Builder dataCollection(String dataCollection) {
                this.dataCollection = dataCollection;
                return this;
            }

            public Builder zdr(Boolean zdr) {
                this.zdr = zdr;
                return this;
            }

            public Builder only(List<String> only) {
                this.only = only;
                return this;
            }

            public Builder ignore(List<String> ignore) {
                this.ignore = ignore;
                return this;
            }

            public Builder quantizations(List<String> quantizations) {
                this.quantizations = quantizations;
                return this;
            }

            /**
             * Sets {@code provider.sort} (for example {@code "price"}, {@code "throughput"}, or
             * {@code "latency"}). Blank strings are treated as unset and omitted; unknown non-blank
             * values are passed through for forward compatibility.
             */
            public Builder sort(String sort) {
                this.sort = sort;
                return this;
            }

            public Builder maxPrice(MaxPrice maxPrice) {
                this.maxPrice = maxPrice;
                return this;
            }

            public ProviderPreferences build() {
                return new ProviderPreferences(this);
            }
        }
    }

    /**
     * Typed representation of OpenRouter's {@code provider.max_price} ceiling object (USD per
     * million tokens for {@code prompt}/{@code completion}, USD per unit for {@code request}/{@code
     * image}).
     */
    public static final class MaxPrice {

        private final Double prompt;
        private final Double completion;
        private final Double request;
        private final Double image;

        private MaxPrice(Builder builder) {
            this.prompt = validatePrice(builder.prompt, "provider.max_price.prompt");
            this.completion = validatePrice(builder.completion, "provider.max_price.completion");
            this.request = validatePrice(builder.request, "provider.max_price.request");
            this.image = validatePrice(builder.image, "provider.max_price.image");
        }

        public static Builder builder() {
            return new Builder();
        }

        /** Returns a mutable builder initialized from this instance. */
        public Builder toBuilder() {
            return new Builder(this);
        }

        public Double getPrompt() {
            return prompt;
        }

        public Double getCompletion() {
            return completion;
        }

        public Double getRequest() {
            return request;
        }

        public Double getImage() {
            return image;
        }

        /** Converts non-null price ceilings into OpenRouter's JSON object structure. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            if (prompt != null) {
                map.put("prompt", prompt);
            }
            if (completion != null) {
                map.put("completion", completion);
            }
            if (request != null) {
                map.put("request", request);
            }
            if (image != null) {
                map.put("image", image);
            }
            return Collections.unmodifiableMap(map);
        }

        public static final class Builder {
            private Double prompt;
            private Double completion;
            private Double request;
            private Double image;

            private Builder() {}

            private Builder(MaxPrice source) {
                this.prompt = source.prompt;
                this.completion = source.completion;
                this.request = source.request;
                this.image = source.image;
            }

            public Builder prompt(Double prompt) {
                this.prompt = prompt;
                return this;
            }

            public Builder completion(Double completion) {
                this.completion = completion;
                return this;
            }

            public Builder request(Double request) {
                this.request = request;
                return this;
            }

            public Builder image(Double image) {
                this.image = image;
                return this;
            }

            public MaxPrice build() {
                return new MaxPrice(this);
            }
        }
    }

    private static List<String> copyNonBlankList(List<String> values, String fieldName) {
        if (values == null) {
            return null;
        }
        List<String> copy = new ArrayList<>(values.size());
        for (String value : values) {
            String trimmed = trimToNull(value);
            if (trimmed == null) {
                throw new IllegalArgumentException(
                        fieldName + " must not contain null or blank entries");
            }
            copy.add(trimmed);
        }
        return Collections.unmodifiableList(copy);
    }

    private static Double validatePrice(Double value, String fieldName) {
        if (value == null) {
            return null;
        }
        if (!Double.isFinite(value) || value < 0.0) {
            throw new IllegalArgumentException(fieldName + " must be a finite non-negative number");
        }
        return value == 0.0 ? 0.0 : value;
    }
}
