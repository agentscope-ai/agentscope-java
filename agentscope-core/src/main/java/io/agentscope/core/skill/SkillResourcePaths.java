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
package io.agentscope.core.skill;

import io.agentscope.core.skill.util.SkillUtil;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;

/** Shared materialization paths for skill resource uploads and their prompt references. */
final class SkillResourcePaths {

    private SkillResourcePaths() {}

    static Optional<Path> resolveDirectory(Path uploadDir, String skillId) {
        if (Arrays.stream(skillId.replace('\\', '/').split("/")).anyMatch(".."::equals)) {
            return Optional.empty();
        }
        String directory = directoryName(skillId);
        return SkillUtil.resolveContainedPath(uploadDir, directory);
    }

    private static String directoryName(String skillId) {
        if (skillId.length() <= 255 && skillId.matches("[A-Za-z0-9_-]+")) {
            return skillId;
        }
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(skillId.getBytes(StandardCharsets.UTF_8));
            // The dot separates derived names from unchanged alphanumeric registry IDs.
            return "skill-"
                    + SkillUtil.parseSkillName(skillId)
                    + "."
                    + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
