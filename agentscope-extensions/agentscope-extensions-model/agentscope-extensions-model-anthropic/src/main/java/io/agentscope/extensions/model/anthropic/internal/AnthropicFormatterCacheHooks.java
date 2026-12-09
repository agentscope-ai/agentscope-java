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
package io.agentscope.extensions.model.anthropic.internal;

import io.agentscope.core.formatter.AbstractBaseFormatter;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicBaseFormatter;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicChatFormatter;
import io.agentscope.extensions.model.anthropic.formatter.AnthropicMultiAgentFormatter;
import java.util.List;

/** Internal compatibility routing for Anthropic formatter prompt-caching hooks. */
public final class AnthropicFormatterCacheHooks {

    private AnthropicFormatterCacheHooks() {}

    private static final ClassValue<CacheHooks> CACHE_HOOKS =
            new ClassValue<>() {
                @Override
                protected CacheHooks computeValue(Class<?> type) {
                    Class<?> singleArgDoFormat = declaringClass(type, "doFormat", List.class);
                    Class<?> scopedDoFormat =
                            declaringClass(type, "doFormat", List.class, GenerateOptions.class);
                    boolean overridesScoped =
                            isCustomHook(scopedDoFormat)
                                    || isCustomHook(
                                            declaringClass(
                                                    type,
                                                    "format",
                                                    List.class,
                                                    GenerateOptions.class))
                                    || isCustomHook(
                                            declaringClass(
                                                    type,
                                                    "format",
                                                    List.class,
                                                    GenerateOptions.class,
                                                    int.class));
                    boolean overridesSingleArgDoFormat = isCustomHook(singleArgDoFormat);
                    boolean overridesLegacy =
                            overridesSingleArgDoFormat
                                    || isCustomHook(declaringClass(type, "format", List.class))
                                    || isCustomHook(
                                            declaringClass(type, "applyCacheControl", List.class));
                    boolean useScoped =
                            overridesScoped || (isBuiltInHook(scopedDoFormat) && !overridesLegacy);
                    return new CacheHooks(
                            useScoped, overridesSingleArgDoFormat && !overridesScoped);
                }
            };

    private record CacheHooks(boolean requestScoped, boolean legacyDoFormat) {}

    private static Class<?> declaringClass(Class<?> type, String name, Class<?>... parameters) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                current.getDeclaredMethod(name, parameters);
                return current;
            } catch (NoSuchMethodException ignored) {
                // Continue walking up the superclass chain.
            }
        }
        return null;
    }

    private static boolean isCustomHook(Class<?> declaringClass) {
        return declaringClass != null
                && declaringClass != AbstractBaseFormatter.class
                && declaringClass != AnthropicBaseFormatter.class
                && !isBuiltInHook(declaringClass);
    }

    private static boolean isBuiltInHook(Class<?> declaringClass) {
        return declaringClass == AnthropicChatFormatter.class
                || declaringClass == AnthropicMultiAgentFormatter.class;
    }

    /** Selects request-scoped cache control based on the formatter hooks actually overridden. */
    public static boolean usesRequestScopedCacheControl(AnthropicBaseFormatter formatter) {
        return CACHE_HOOKS.get(formatter.getClass()).requestScoped();
    }

    public static boolean usesLegacyDoFormat(AnthropicBaseFormatter formatter) {
        return CACHE_HOOKS.get(formatter.getClass()).legacyDoFormat();
    }
}
