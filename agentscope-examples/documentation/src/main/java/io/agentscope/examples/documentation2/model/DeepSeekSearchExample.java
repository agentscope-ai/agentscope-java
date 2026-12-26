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
package io.agentscope.examples.documentation2.model;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekSearchTool;
import java.util.ArrayList;
import java.util.List;

/**
 * Set DEEPSEEK_API_KEY to search for images with the DeepSeek Search API. Successful requests with
 * results incur a search fee.
 */
public class DeepSeekSearchExample {

    /**
     * Search by keyword, or provide an image URL to find similar images. By default, request one
     * result. Pass {@code --deduplicate} to request three and filter out near-duplicates.
     *
     * @param args optional {@code --deduplicate} flag and optional public image URL
     */
    public static void main(String[] args) {
        var search = new DeepSeekSearchTool(System.getenv("DEEPSEEK_API_KEY"));
        var arguments = new ArrayList<>(List.of(args));
        int count = 1;
        if (arguments.remove("--deduplicate")) {
            search = search.withImageDeduplication();
            count = 3;
        }

        ToolResultBlock result;
        if (arguments.isEmpty()) {
            result = search.search("text_to_image", "red panda", null, count, false).block();
        } else {
            var image = new DeepSeekSearchTool.Image(arguments.get(0), null, null);
            result = search.search("image_to_image", null, image, count, false).block();
        }

        for (ContentBlock block : result.getOutput()) {
            if (block instanceof TextBlock text) {
                System.out.println(text.getText());
            } else if (block instanceof ImageBlock image
                    && image.getSource() instanceof URLSource url) {
                System.out.println(url.getUrl());
            }
        }
    }
}
