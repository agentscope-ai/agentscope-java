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
package io.agentscope.extensions.hub.skill;

import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.util.SkillUtil;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Unpacks streaming {@link SkillArchive} payloads into {@link AgentSkill} instances, {@link
 * AgentSkillRepository} backends, or local skill directories consumable by {@link
 * io.agentscope.core.skill.repository.FileSystemSkillRepository} and Harness {@code
 * MarketplaceStager}.
 *
 * <p>Accepts both root-level ZIP packages ({@code SKILL.md} at archive root) and single-directory
 * ZIP packages ({@code <dir>/SKILL.md}), while enforcing entry-count caps, total uncompressed byte
 * caps, valid skill naming ({@link SkillUtil#requireValidSkillName}), and Zip-Slip containment
 * ({@link SkillUtil#resolveContainedPath}).
 */
public final class SkillArchiveInstaller {

    public static final int DEFAULT_MAX_ENTRIES = 512;
    public static final long DEFAULT_MAX_UNPACKED_BYTES = 32L * 1024 * 1024;
    private static final String SKILL_FILE_NAME = "SKILL.md";
    private static final int PIPE_BUFFER_SIZE = 64 * 1024;

    private final int maxEntries;
    private final long maxUnpackedBytes;

    public SkillArchiveInstaller() {
        this(DEFAULT_MAX_ENTRIES, DEFAULT_MAX_UNPACKED_BYTES);
    }

    public SkillArchiveInstaller(int maxEntries, long maxUnpackedBytes) {
        if (maxEntries < 1) {
            throw new IllegalArgumentException("maxEntries must be >= 1");
        }
        if (maxUnpackedBytes < 1024) {
            throw new IllegalArgumentException("maxUnpackedBytes must be >= 1024");
        }
        this.maxEntries = maxEntries;
        this.maxUnpackedBytes = maxUnpackedBytes;
    }

    /**
     * Stream-unpack a {@link SkillArchive} into an in-memory {@link AgentSkill}.
     *
     * @param archive opened skill archive
     * @param source skill source identifier (for example {@code "clawhub"})
     * @return unpacked {@link AgentSkill}
     */
    public Mono<AgentSkill> toAgentSkill(SkillArchive archive, String source) {
        Objects.requireNonNull(archive, "archive must not be null");
        String resolvedSource = (source == null || source.isBlank()) ? "clawhub" : source;
        return streamUnpackEntries(archive)
                .map(
                        unpacked -> {
                            Map<String, String> textResources = new LinkedHashMap<>();
                            for (Map.Entry<String, byte[]> entry :
                                    unpacked.resources().entrySet()) {
                                textResources.put(
                                        entry.getKey(),
                                        new String(entry.getValue(), StandardCharsets.UTF_8));
                            }
                            AgentSkill skill =
                                    SkillUtil.createFrom(
                                            unpacked.skillMarkdown(),
                                            textResources,
                                            resolvedSource);
                            SkillUtil.requireValidSkillName(skill.getName());
                            return skill;
                        });
    }

    /**
     * Unpack a {@link SkillArchive} and persist it into a writable {@link AgentSkillRepository}.
     *
     * @param archive opened skill archive
     * @param repository target writable repository
     * @param force whether to overwrite an existing skill of the same name in {@code repository}
     * @return saved {@link AgentSkill}
     */
    public Mono<AgentSkill> installToRepository(
            SkillArchive archive, AgentSkillRepository repository, boolean force) {
        Objects.requireNonNull(repository, "repository must not be null");
        if (!repository.isWriteable()) {
            archive.close();
            return Mono.error(
                    new IllegalStateException(
                            "Target AgentSkillRepository is read-only: " + repository.getSource()));
        }
        return toAgentSkill(archive, repository.getSource())
                .publishOn(Schedulers.boundedElastic())
                .map(
                        skill -> {
                            boolean saved = repository.save(List.of(skill), force);
                            if (!saved) {
                                throw new IllegalStateException(
                                        "Repository rejected saving skill '"
                                                + skill.getName()
                                                + "' (force="
                                                + force
                                                + ")");
                            }
                            return skill;
                        });
    }

    /**
     * Stream-unpack a {@link SkillArchive} onto disk under {@code skillsRoot/<skill-name>/} so it
     * can be mounted directly via {@link
     * io.agentscope.core.skill.repository.FileSystemSkillRepository} and staged by Harness {@code
     * MarketplaceStager}.
     *
     * <p>Binary resource bytes are written verbatim without UTF-8 transcoding, and extraction takes
     * place inside a sibling temporary directory before moving into place.
     *
     * @param archive opened skill archive
     * @param skillsRoot parent directory holding skill subdirectories
     * @param overwrite whether to replace an existing {@code skillsRoot/<skill-name>} directory
     * @return installed skill directory path ({@code skillsRoot/<skill-name>})
     */
    public Mono<Path> installToDirectory(SkillArchive archive, Path skillsRoot, boolean overwrite) {
        Objects.requireNonNull(archive, "archive must not be null");
        Objects.requireNonNull(skillsRoot, "skillsRoot must not be null");
        return streamUnpackEntries(archive)
                .publishOn(Schedulers.boundedElastic())
                .map(
                        unpacked -> {
                            AgentSkill parsed =
                                    SkillUtil.createFrom(
                                            unpacked.skillMarkdown(), Map.of(), "clawhub");
                            String skillName = parsed.getName();
                            SkillUtil.requireValidSkillName(skillName);

                            Path root = skillsRoot.toAbsolutePath().normalize();
                            try {
                                Files.createDirectories(root);
                                Path targetDir =
                                        SkillUtil.resolveContainedPath(root, skillName)
                                                .orElseThrow(
                                                        () ->
                                                                new IllegalArgumentException(
                                                                        "Resolved skill path"
                                                                            + " escapes skillsRoot:"
                                                                            + " "
                                                                                + skillName));

                                if (Files.exists(targetDir) && !overwrite) {
                                    throw new IllegalStateException(
                                            "Skill directory already exists: " + targetDir);
                                }

                                Path stagingDir =
                                        Files.createTempDirectory(root, ".clawhub-stage-");
                                try {
                                    Files.writeString(
                                            stagingDir.resolve(SKILL_FILE_NAME),
                                            unpacked.skillMarkdown(),
                                            StandardCharsets.UTF_8);
                                    for (Map.Entry<String, byte[]> entry :
                                            unpacked.resources().entrySet()) {
                                        Path dest =
                                                SkillUtil.resolveContainedPath(
                                                                stagingDir, entry.getKey())
                                                        .orElseThrow(
                                                                () ->
                                                                        new IllegalArgumentException(
                                                                                "Archive resource"
                                                                                        + " escapes"
                                                                                        + " skill"
                                                                                        + " root: "
                                                                                        + entry
                                                                                                .getKey()));
                                        Path parent = dest.getParent();
                                        if (parent != null) {
                                            Files.createDirectories(parent);
                                        }
                                        Files.write(dest, entry.getValue());
                                    }

                                    if (Files.exists(targetDir)) {
                                        deleteRecursively(targetDir);
                                    }
                                    Files.move(
                                            stagingDir,
                                            targetDir,
                                            StandardCopyOption.REPLACE_EXISTING);
                                    return targetDir;
                                } catch (Throwable t) {
                                    deleteRecursivelyQuietly(stagingDir);
                                    throw t;
                                }
                            } catch (IOException e) {
                                throw new IllegalStateException(
                                        "Failed to install skill archive into " + root, e);
                            }
                        });
    }

    private Mono<UnpackedSkill> streamUnpackEntries(SkillArchive archive) {
        if (archive.format() != SkillArchive.Format.ZIP) {
            archive.close();
            return Mono.error(
                    new IllegalArgumentException(
                            "Unsupported skill archive format: " + archive.format().wireValue()));
        }

        return Mono.fromCallable(
                        () -> {
                            PipedInputStream pipeIn = new PipedInputStream(PIPE_BUFFER_SIZE);
                            PipedOutputStream pipeOut = new PipedOutputStream(pipeIn);
                            AtomicReference<Throwable> streamError = new AtomicReference<>();

                            Disposable subscription =
                                    archive.stream()
                                            .publishOn(Schedulers.boundedElastic())
                                            .subscribe(
                                                    chunk -> {
                                                        try {
                                                            pipeOut.write(chunk);
                                                        } catch (IOException e) {
                                                            streamError.compareAndSet(null, e);
                                                            closeQuietly(pipeOut);
                                                        }
                                                    },
                                                    err -> {
                                                        streamError.compareAndSet(null, err);
                                                        closeQuietly(pipeOut);
                                                    },
                                                    () -> closeQuietly(pipeOut));

                            try (archive;
                                    InputStream in = pipeIn) {
                                UnpackedSkill unpacked = readZip(in);
                                Throwable upstreamErr = streamError.get();
                                if (upstreamErr != null) {
                                    if (upstreamErr instanceof Exception ex) {
                                        throw ex;
                                    }
                                    throw new IOException("Archive stream failed", upstreamErr);
                                }
                                return unpacked;
                            } finally {
                                subscription.dispose();
                                closeQuietly(pipeOut);
                            }
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    private UnpackedSkill readZip(InputStream rawIn) throws IOException {
        List<RawEntry> rawEntries = new ArrayList<>();
        long totalBytes = 0L;
        int entryCount = 0;

        try (ZipInputStream zis = new ZipInputStream(rawIn, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            byte[] buf = new byte[8192];
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String normalized = normalizeEntryPath(entry.getName());
                if (isIgnoredMetadataEntry(normalized)) {
                    continue;
                }
                entryCount++;
                if (entryCount > maxEntries) {
                    throw new IllegalArgumentException(
                            "Skill archive exceeds maximum entry count of " + maxEntries);
                }

                ByteArrayOutputStream entryBytes = new ByteArrayOutputStream();
                int n;
                while ((n = zis.read(buf)) >= 0) {
                    totalBytes += n;
                    if (totalBytes > maxUnpackedBytes) {
                        throw new IllegalArgumentException(
                                "Skill archive exceeds maximum unpacked size of "
                                        + maxUnpackedBytes
                                        + " bytes");
                    }
                    entryBytes.write(buf, 0, n);
                }
                rawEntries.add(new RawEntry(normalized, entryBytes.toByteArray()));
            }
        }

        if (rawEntries.isEmpty()) {
            throw new IllegalArgumentException("Skill archive contains no files");
        }

        boolean hasRootSkillMd =
                rawEntries.stream().anyMatch(e -> SKILL_FILE_NAME.equals(e.path()));
        String prefixToStrip = "";
        if (!hasRootSkillMd) {
            String candidateRoot = null;
            for (RawEntry e : rawEntries) {
                int slash = e.path().indexOf('/');
                if (slash <= 0) {
                    throw new IllegalArgumentException(
                            "Archive missing root SKILL.md and entries do not share a single root"
                                    + " directory");
                }
                String firstSeg = e.path().substring(0, slash);
                if (candidateRoot == null) {
                    candidateRoot = firstSeg;
                } else if (!candidateRoot.equals(firstSeg)) {
                    throw new IllegalArgumentException(
                            "Zip entries must share a single root directory when SKILL.md is not"
                                    + " at archive root");
                }
            }
            prefixToStrip = candidateRoot + "/";
        }

        String skillMarkdown = null;
        Map<String, byte[]> resources = new LinkedHashMap<>();
        for (RawEntry e : rawEntries) {
            String rel =
                    prefixToStrip.isEmpty() ? e.path() : e.path().substring(prefixToStrip.length());
            if (rel.isEmpty()) {
                continue;
            }
            if (SKILL_FILE_NAME.equals(rel)) {
                if (skillMarkdown != null) {
                    throw new IllegalArgumentException("Multiple SKILL.md entries found in zip");
                }
                skillMarkdown = new String(e.bytes(), StandardCharsets.UTF_8);
            } else {
                resources.put(rel, e.bytes());
            }
        }

        if (skillMarkdown == null) {
            throw new IllegalArgumentException("SKILL.md not found in skill archive");
        }
        return new UnpackedSkill(skillMarkdown, resources);
    }

    private static String normalizeEntryPath(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new IllegalArgumentException("Zip entry name must not be empty");
        }
        String normalized = rawName.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains(":")) {
            throw new IllegalArgumentException("Zip entry must be a relative path: " + rawName);
        }
        String[] segments = normalized.split("/");
        List<String> clean = new ArrayList<>(segments.length);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                throw new IllegalArgumentException(
                        "Zip entry must not contain parent traversal segments: " + rawName);
            }
            clean.add(seg);
        }
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("Zip entry resolves to empty path: " + rawName);
        }
        return String.join("/", clean);
    }

    private static boolean isIgnoredMetadataEntry(String normalized) {
        return normalized.startsWith("__MACOSX/")
                || ".DS_Store".equals(normalized)
                || normalized.endsWith("/.DS_Store");
    }

    private static void closeQuietly(PipedOutputStream out) {
        try {
            out.close();
        } catch (IOException ignored) {
            // Consumer may have closed early on validation error.
        }
    }

    private static void deleteRecursivelyQuietly(Path dir) {
        try {
            if (Files.exists(dir)) {
                deleteRecursively(dir);
            }
        } catch (IOException ignored) {
            // Best-effort temp cleanup.
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        Files.walkFileTree(
                root,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                            throws IOException {
                        Files.deleteIfExists(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path dir, IOException exc)
                            throws IOException {
                        Files.deleteIfExists(dir);
                        return FileVisitResult.CONTINUE;
                    }
                });
    }

    private record RawEntry(String path, byte[] bytes) {}

    private record UnpackedSkill(String skillMarkdown, Map<String, byte[]> resources) {}
}
