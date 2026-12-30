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
package io.agentscope.extensions.model.openai.formatter;

import io.agentscope.core.formatter.MediaUtils;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.extensions.model.openai.dto.OpenAIContentPart;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import reactor.core.scheduler.Schedulers;

/** One Chat Completions request shares a single decoded PDF byte budget across all user turns. */
final class OpenAIPdfInput {
    // Each file must be under 50 MB; all files together may total 50 MB.
    // https://developers.openai.com/api/docs/guides/file-inputs
    private static final int MAX_BYTES = 50_000_000;
    private static final String PDF = "application/pdf";
    private int remaining = MAX_BYTES;

    /** Return null to let the caller keep the existing document reference. */
    OpenAIContentPart convert(DocumentBlock doc) {
        if (!allowsPdf(doc.getMimeType()) || remaining == 0) {
            return null;
        }
        int limit = Math.min(remaining, MAX_BYTES - 1);
        String name = doc.getName();
        String data;
        int size;
        try {
            if (doc.getSource() instanceof Base64Source source) {
                data = source.getData();
                if (!PDF.equalsIgnoreCase(MediaUtils.resolveMimeType(source))
                        || data.isEmpty()
                        || data.length() > ((limit + 2) / 3) * 4) {
                    return null;
                }
                size = Base64.getDecoder().decode(data).length;
            } else if (doc.getSource() instanceof URLSource source) {
                if (Schedulers.isInNonBlockingThread() || !allowsPdf(source.getMimeType())) {
                    return null;
                }
                Path path = localPath(source.getUrl());
                if (path == null
                        || (!PDF.equalsIgnoreCase(doc.getMimeType())
                                && !PDF.equalsIgnoreCase(MediaUtils.resolveMimeType(source)))
                        || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(path) > limit) {
                    return null;
                }
                // MediaUtils.fileToBase64 checks size before opening. Also bound the read in
                // case the file grows or earlier messages have consumed most of the budget.
                byte[] bytes;
                try (InputStream stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                    bytes = stream.readNBytes(limit + 1);
                }
                // A caller-supplied MIME hint alone must not expose unrelated local files.
                if (bytes.length > limit
                        || bytes.length < 5
                        || !"%PDF-".equals(new String(bytes, 0, 5, StandardCharsets.US_ASCII))) {
                    return null;
                }
                size = bytes.length;
                data = Base64.getEncoder().encodeToString(bytes);
                if (name == null || name.isBlank()) {
                    name = path.getFileName().toString();
                }
            } else {
                return null;
            }
        } catch (IOException | IllegalArgumentException | SecurityException ex) {
            return null;
        }
        if (size > limit) {
            return null;
        }
        remaining -= size;
        return OpenAIContentPart.file(filename(name), "data:application/pdf;base64," + data);
    }

    private static Path localPath(String url) {
        if (url.regionMatches(true, 0, "file:", 0, 5)) {
            URI uri = URI.create(url);
            if (uri.getAuthority() != null
                    || uri.getPath() == null
                    || uri.getPath().replace('\\', '/').startsWith("//")) {
                return null;
            }
            return Path.of(uri);
        }
        if (!MediaUtils.isLocalFile(url)
                || url.replace('\\', '/').startsWith("//")
                || url.contains("://")) {
            return null;
        }
        return Path.of(url);
    }

    private static boolean allowsPdf(String hint) {
        return hint == null || hint.isBlank() || PDF.equalsIgnoreCase(hint);
    }

    private static String filename(String name) {
        if (name == null || name.isBlank()) {
            return "document.pdf";
        }
        String base =
                name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1).strip();
        if (base.isBlank() || base.chars().anyMatch(Character::isISOControl)) {
            return "document.pdf";
        }
        return base.toLowerCase(Locale.ROOT).endsWith(".pdf") ? base : base + ".pdf";
    }
}
