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

package io.agentscope.core.skill.util;

import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.util.MarkdownSkillParser.ParsedMarkdown;
import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Utility class for file system operations related to skills.
 *
 * <p>This class provides reusable operations for loading, listing, saving, and
 * deleting skills on the file system. It is designed to be shared by multiple
 * repositories such as file system and Git based repositories.
 *
 */
public final class SkillFileSystemHelper {

    private static final Logger logger = LoggerFactory.getLogger(SkillFileSystemHelper.class);
    private static final String SKILL_FILE_NAME = "SKILL.md";

    /** Default maximum skill-root depth for opt-in recursive directory discovery. */
    public static final int DEFAULT_MAX_SCAN_DEPTH = 5;

    private SkillFileSystemHelper() {}

    /** Options shared by the recursive skill discovery overloads. */
    private record ScanOptions(boolean scanSubdir, int maxScanDepth) {
        private ScanOptions {
            if (maxScanDepth < 1) {
                throw new IllegalArgumentException("maxScanDepth must be greater than zero");
            }
        }
    }

    /**
     * Reads a relative resource from a skill directory, using {@code base64:} for binary data.
     * Absolute paths, traversal sequences, and directories are rejected.
     */
    public static Optional<String> readResource(Path originDir, String path) {
        Optional<Path> resolved = resolveResourcePath(originDir, path);
        if (resolved.isEmpty()) {
            return Optional.empty();
        }
        Path target = resolved.get();
        try {
            return Optional.of(Files.readString(target, StandardCharsets.UTF_8));
        } catch (MalformedInputException e) {
            try {
                byte[] bytes = Files.readAllBytes(target);
                return Optional.of("base64:" + Base64.getEncoder().encodeToString(bytes));
            } catch (IOException ex) {
                logger.warn("Failed to read binary resource {}: {}", target, ex.getMessage());
                return Optional.empty();
            }
        } catch (IOException e) {
            logger.warn("Failed to read resource {}: {}", target, e.getMessage());
            return Optional.empty();
        }
    }

    /** Reads the original resource bytes with the same relative-path rules as {@link #readResource}. */
    public static Optional<byte[]> readResourceBinary(Path originDir, String path) {
        Optional<Path> resolved = resolveResourcePath(originDir, path);
        if (resolved.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readAllBytes(resolved.get()));
        } catch (IOException e) {
            logger.warn("Failed to read binary resource {}: {}", resolved.get(), e.getMessage());
            return Optional.empty();
        }
    }

    private static Optional<Path> resolveResourcePath(Path originDir, String path) {
        Optional<String> relative = sanitizeRelativePath(path);
        if (relative.isEmpty()) {
            return Optional.empty();
        }
        Path target = originDir.resolve(relative.get()).normalize();
        if (!target.startsWith(originDir)
                || !Files.isRegularFile(target)
                || !Files.isReadable(target)) {
            return Optional.empty();
        }
        return Optional.of(target);
    }

    /** Lists readable relative support-file paths for a skill's missing-resource response. */
    public static List<String> listResourcePaths(Path originDir) {
        List<String> entries = new ArrayList<>();
        try (var stream = Files.walk(originDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(Files::isReadable)
                    .forEach(
                            p -> {
                                String rel = originDir.relativize(p).toString().replace('\\', '/');
                                if (!rel.isBlank() && !SKILL_FILE_NAME.equals(rel)) {
                                    entries.add(rel);
                                }
                            });
        } catch (IOException e) {
            logger.debug(
                    "Failed to enumerate {} for not-found listing: {}", originDir, e.getMessage());
        }
        return List.copyOf(entries);
    }

    private static Optional<String> sanitizeRelativePath(String path) {
        if (path == null || path.isBlank()) {
            return Optional.empty();
        }
        String normalized = path.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains("..")) {
            return Optional.empty();
        }
        if (".".equals(normalized) || "./".equals(normalized)) {
            return Optional.empty();
        }
        return Optional.of(normalized);
    }

    /**
     * Loads a skill by name from the given base directory.
     *
     * @param baseDir The base directory containing skill folders
     * @param skillName The skill name to load
     * @param source The source identifier for the created skill
     * @return The loaded AgentSkill
     * @throws IllegalArgumentException if the skill cannot be found or is invalid
     */
    public static AgentSkill loadSkill(Path baseDir, String skillName, String source) {
        return loadSkill(baseDir, skillName, source, true, false, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Loads a skill by name from the given base directory with optional recursive discovery.
     *
     * @param baseDir The base directory containing skill folders
     * @param skillName The skill name to load
     * @param source The source identifier for the created skill
     * @param includeResources when {@code false}, support resources are left unloaded
     * @param scanSubdir whether to search nested category directories
     * @param maxScanDepth maximum skill-root depth below {@code baseDir}
     * @return The loaded AgentSkill
     * @throws IllegalArgumentException if the skill cannot be found or is invalid
     */
    public static AgentSkill loadSkill(
            Path baseDir,
            String skillName,
            String source,
            boolean includeResources,
            boolean scanSubdir,
            int maxScanDepth) {
        Path skillDir =
                findSkillDirectoryByName(
                                baseDir, skillName, new ScanOptions(scanSubdir, maxScanDepth))
                        .orElseThrow(
                                () ->
                                        new IllegalArgumentException(
                                                "Skill directory does not exist for skill name: "
                                                        + skillName));
        return loadSkillFromDirectory(skillDir, source, includeResources);
    }

    /**
     * Loads a skill from a specific directory, eagerly reading every non-hidden file in the
     * skill tree into memory. Equivalent to {@link #loadSkillFromDirectory(Path, String, boolean)
     * loadSkillFromDirectory(skillDir, source, true)}.
     */
    public static AgentSkill loadSkillFromDirectory(Path skillDir, String source) {
        return loadSkillFromDirectory(skillDir, source, true);
    }

    /**
     * Loads a skill from a specific directory.
     *
     * <p>The returned skill always carries an absolute {@code originDir} matching {@code skillDir},
     * so callers (prompt provider, load tool) can address files on disk without a second copy.
     *
     * @param skillDir The directory containing SKILL.md
     * @param source The source identifier for the created skill
     * @param includeResources when {@code true}, all non-hidden files under {@code skillDir} are
     *     pre-loaded into the skill's in-memory resource map (legacy behavior). When {@code false},
     *     only SKILL.md is read; callers fall back to disk through {@code originDir} on demand.
     * @return The loaded AgentSkill (with {@code originDir} populated)
     * @throws IllegalArgumentException if SKILL.md is missing or invalid
     */
    public static AgentSkill loadSkillFromDirectory(
            Path skillDir, String source, boolean includeResources) {
        if (!Files.exists(skillDir)) {
            throw new IllegalArgumentException("Skill directory does not exist: " + skillDir);
        }

        if (!Files.isDirectory(skillDir)) {
            throw new IllegalArgumentException("Skill path is not a directory: " + skillDir);
        }

        Path skillFile = skillDir.resolve(SKILL_FILE_NAME);
        if (!Files.exists(skillFile)) {
            throw new IllegalArgumentException(
                    "SKILL.md not found in skill directory: " + skillDir);
        }

        try {
            String skillMdContent = Files.readString(skillFile, StandardCharsets.UTF_8);
            Map<String, String> resources =
                    includeResources ? loadResources(skillDir, skillFile) : null;
            AgentSkill base = SkillUtil.createFrom(skillMdContent, resources, source);
            return base.toBuilder()
                    .originDir(skillDir.toAbsolutePath().normalize())
                    .resourcesLoaded(includeResources)
                    .build();
        } catch (IOException e) {
            throw new RuntimeException("Failed to load skill from: " + skillDir, e);
        }
    }

    /**
     * Returns the skill root directories below {@code baseDir}.
     *
     * <p>With {@code scanSubdir=false} this is the legacy single-level scan. With {@code
     * scanSubdir=true} directories are walked recursively up to {@code maxScanDepth}, dot-prefixed
     * directories are pruned, nested symbolic links are not followed, and a directory containing a
     * manifest is treated as a skill root without descending into its resources.
     *
     * @param baseDir root directory containing skill folders
     * @param scanSubdir whether to scan nested category directories
     * @param maxScanDepth maximum depth of a skill root below {@code baseDir}
     * @return skill root directories sorted by relative path
     */
    public static List<Path> scanSkillDirectories(
            Path baseDir, boolean scanSubdir, int maxScanDepth) {
        ScanOptions options = new ScanOptions(scanSubdir, maxScanDepth);
        List<Path> skillDirs = new ArrayList<>();

        if (!options.scanSubdir()) {
            try (Stream<Path> subdirs = Files.list(baseDir)) {
                subdirs.filter(Files::isDirectory)
                        .forEach(
                                dir -> {
                                    if (hasSkillManifest(dir)) {
                                        skillDirs.add(dir);
                                    }
                                });
            } catch (IOException e) {
                throw new RuntimeException("Failed to list skill directories", e);
            }
        } else {
            boolean depthLimited;
            try {
                depthLimited =
                        collectSkillDirectories(baseDir, 1, options.maxScanDepth(), skillDirs);
            } catch (IOException e) {
                throw new RuntimeException("Failed to list skill directories", e);
            }
            if (depthLimited) {
                logger.warn(
                        "Skill scan reached maxScanDepth={} under '{}'; deeper directories were not"
                                + " scanned",
                        options.maxScanDepth(),
                        baseDir);
            }
        }
        Path absoluteBase = baseDir.toAbsolutePath().normalize();
        skillDirs.sort(
                Comparator.comparing(
                        dir ->
                                absoluteBase
                                        .relativize(dir.toAbsolutePath().normalize())
                                        .toString()
                                        .replace('\\', '/')));
        return skillDirs;
    }

    /**
     * Collects nested skill directories depth-first. Returns whether the depth limit cut off a
     * directory that did not itself contain a skill manifest.
     */
    private static boolean collectSkillDirectories(
            Path dir, int depth, int maxScanDepth, List<Path> skillDirs) throws IOException {
        boolean depthLimited = false;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                if (!Files.isDirectory(entry)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (name.startsWith(".")) {
                    continue;
                }
                boolean symbolicLink = Files.isSymbolicLink(entry);
                if (symbolicLink && depth > 1) {
                    continue;
                }
                boolean hasManifest = hasSkillManifest(entry);
                if (hasManifest) {
                    skillDirs.add(entry);
                    continue;
                }
                if (symbolicLink) {
                    continue;
                }
                if (depth >= maxScanDepth) {
                    depthLimited = true;
                    continue;
                }
                try {
                    depthLimited |=
                            collectSkillDirectories(entry, depth + 1, maxScanDepth, skillDirs);
                } catch (IOException | DirectoryIteratorException e) {
                    logger.warn(
                            "Failed to scan skill directories in '{}': {}", entry, e.getMessage());
                }
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        return depthLimited;
    }

    /**
     * Checks for the manifest while retaining top-level symbolic-link behavior from the legacy
     * repository scan (a link to a skill directory containing SKILL.md is still discoverable).
     */
    private static boolean hasSkillManifest(Path dir) {
        return hasSkillFile(dir)
                || (Files.isSymbolicLink(dir) && Files.isRegularFile(dir.resolve(SKILL_FILE_NAME)));
    }

    /**
     * Retrieves all skill names by parsing SKILL.md metadata in each skill folder.
     *
     * @param baseDir The base directory containing skill folders
     * @return A list of skill names sorted alphabetically
     */
    public static List<String> getAllSkillNames(Path baseDir) {
        return getAllSkillNames(baseDir, false, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Retrieves all skill names, optionally scanning nested category directories.
     *
     * @param baseDir The base directory containing skill folders
     * @param scanSubdir whether to search nested category directories
     * @param maxScanDepth maximum skill-root depth below {@code baseDir}
     * @return A list of skill names sorted alphabetically
     */
    public static List<String> getAllSkillNames(
            Path baseDir, boolean scanSubdir, int maxScanDepth) {
        List<String> skillNames = new ArrayList<>();
        for (Path dir : scanSkillDirectories(baseDir, scanSubdir, maxScanDepth)) {
            readSkillName(dir).ifPresent(skillNames::add);
        }
        skillNames.sort(String::compareTo);
        return skillNames;
    }

    /**
     * Retrieves all skills from the base directory with resources pre-loaded into memory.
     * Equivalent to {@link #getAllSkills(Path, String, boolean) getAllSkills(baseDir, source,
     * true)}.
     */
    public static List<AgentSkill> getAllSkills(Path baseDir, String source) {
        return getAllSkills(baseDir, source, true);
    }

    /**
     * Retrieves all skills from the base directory.
     *
     * @param baseDir The base directory containing skill folders
     * @param source The source identifier for created skills
     * @param includeResources when {@code false}, each skill's resource map is left empty and
     *     callers must rely on the skill's {@code originDir} for disk-side reads
     * @return A list of skills
     */
    public static List<AgentSkill> getAllSkills(
            Path baseDir, String source, boolean includeResources) {
        return getAllSkills(baseDir, source, includeResources, false, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Retrieves all skills, optionally scanning nested category directories.
     *
     * @param baseDir The base directory containing skill folders
     * @param source The source identifier for created skills
     * @param includeResources when {@code false}, each skill's resource map is left unloaded
     * @param scanSubdir whether to search nested category directories
     * @param maxScanDepth maximum skill-root depth below {@code baseDir}
     * @return A list of skills sorted by relative skill directory path in recursive mode
     */
    public static List<AgentSkill> getAllSkills(
            Path baseDir,
            String source,
            boolean includeResources,
            boolean scanSubdir,
            int maxScanDepth) {
        List<AgentSkill> skills = new ArrayList<>();
        for (Path dir : scanSkillDirectories(baseDir, scanSubdir, maxScanDepth)) {
            try {
                skills.add(loadSkillFromDirectory(dir, source, includeResources));
            } catch (Exception e) {
                logger.warn("Failed to load skill from '{}': {}", dir, e.getMessage(), e);
            }
        }
        return skills;
    }

    /**
     * Saves skills to the base directory.
     *
     * @param baseDir The base directory to save skills
     * @param skills The skills to save
     * @param force Whether to overwrite existing skills
     * @return true if all skills were saved, false otherwise
     */
    public static boolean saveSkills(Path baseDir, List<AgentSkill> skills, boolean force) {
        return saveSkills(baseDir, skills, force, false, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Saves skills to the base directory, optionally updating skills found in nested directories.
     *
     * <p>With recursive discovery enabled, {@code force} only overwrites a directory identified as
     * the skill with the same name. An existing fallback path that is not identified as that skill
     * (for example, a category directory) is left untouched and the save is skipped.
     *
     * @param baseDir The base directory to save skills
     * @param skills The skills to save
     * @param force Whether to overwrite existing skills
     * @param scanSubdir whether to locate existing skills in nested category directories
     * @param maxScanDepth maximum skill-root depth below {@code baseDir}
     * @return true if all skills were saved, false otherwise
     */
    public static boolean saveSkills(
            Path baseDir,
            List<AgentSkill> skills,
            boolean force,
            boolean scanSubdir,
            int maxScanDepth) {
        if (skills == null || skills.isEmpty()) {
            return false;
        }
        ScanOptions options = new ScanOptions(scanSubdir, maxScanDepth);

        int size = skills.size();
        int saveCount = 0;
        try {
            for (AgentSkill skill : skills) {
                String skillName = skill.getName();
                Optional<Path> discoveredSkillDir =
                        findSkillDirectoryByName(baseDir, skillName, options);
                Path skillDir =
                        discoveredSkillDir.orElseGet(
                                () -> validateAndResolvePath(baseDir, skillName));

                if (Files.exists(skillDir)) {
                    if (!force) {
                        logger.info(
                                "Skill directory already exists and force=false: {}", skillName);
                        continue; // Skip to the next skill if force=false
                    } else if (options.scanSubdir() && discoveredSkillDir.isEmpty()) {
                        logger.warn(
                                "Refusing to overwrite '{}': it was not identified as skill '{}'",
                                skillDir,
                                skillName);
                        continue;
                    } else if (skill.isResourcesLoaded()) {
                        logger.info("Overwriting existing skill directory: {}", skillName);
                        deleteDirectory(skillDir);
                    } else {
                        logger.info(
                                "Updating lazy skill '{}' in place; preserving unloaded resources",
                                skillName);
                    }
                }

                Files.createDirectories(skillDir);

                String skillMdContent =
                        MarkdownSkillParser.generate(skill.getMetadata(), skill.getSkillContent());

                Path skillFile = skillDir.resolve(SKILL_FILE_NAME);
                Files.writeString(skillFile, skillMdContent, StandardCharsets.UTF_8);

                Map<String, String> resources = skill.getResources();
                for (Map.Entry<String, String> entry : resources.entrySet()) {
                    Path resourceFile = skillDir.resolve(entry.getKey());
                    Files.createDirectories(resourceFile.getParent());
                    String content = entry.getValue();
                    if (content != null && content.startsWith("base64:")) {
                        String base64 = content.substring("base64:".length());
                        byte[] bytes = Base64.getDecoder().decode(base64);
                        Files.write(resourceFile, bytes);
                    } else {
                        Files.writeString(resourceFile, content, StandardCharsets.UTF_8);
                    }
                }

                saveCount++;
                logger.info("Successfully saved skill: {}", skillName);
            }
            boolean allSaved = (size == saveCount);
            if (!allSaved) {
                logger.warn("Not all skills were saved. Saved {} of {}", saveCount, size);
            }

            return allSaved;
        } catch (IOException e) {
            logger.error("Failed to save skills", e);
            throw new RuntimeException("Failed to save skills", e);
        }
    }

    /**
     * Deletes a skill by name based on SKILL.md metadata.
     *
     * @param baseDir The base directory containing skill folders
     * @param skillName The skill name to delete
     * @return true if deleted, false if not found
     */
    public static boolean deleteSkill(Path baseDir, String skillName) {
        return deleteSkill(baseDir, skillName, false, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Deletes a skill by name, optionally searching nested category directories.
     *
     * @param baseDir The base directory containing skill folders
     * @param skillName The skill name to delete
     * @param scanSubdir whether to search nested category directories
     * @param maxScanDepth maximum skill-root depth below {@code baseDir}
     * @return true if deleted, false if not found
     */
    public static boolean deleteSkill(
            Path baseDir, String skillName, boolean scanSubdir, int maxScanDepth) {
        Optional<Path> skillDir =
                findSkillDirectoryByName(
                        baseDir, skillName, new ScanOptions(scanSubdir, maxScanDepth));
        if (skillDir.isEmpty()) {
            logger.warn("Skill directory does not exist: {}", skillName);
            return false;
        }

        try {
            deleteDirectory(skillDir.get());
            logger.info("Successfully deleted skill: {}", skillName);
            return true;
        } catch (IOException e) {
            logger.error("Failed to delete skill: {}", skillName, e);
            throw new RuntimeException("Failed to delete skill: " + skillName, e);
        }
    }

    /**
     * Checks whether a skill exists by scanning SKILL.md metadata.
     *
     * @param baseDir The base directory containing skill folders
     * @param skillName The skill name to check
     * @return true if a matching skill exists
     */
    public static boolean skillExists(Path baseDir, String skillName) {
        return skillExists(baseDir, skillName, false, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Checks whether a skill exists, optionally searching nested category directories.
     *
     * @param baseDir The base directory containing skill folders
     * @param skillName The skill name to check
     * @param scanSubdir whether to search nested category directories
     * @param maxScanDepth maximum skill-root depth below {@code baseDir}
     * @return true if a matching skill exists
     */
    public static boolean skillExists(
            Path baseDir, String skillName, boolean scanSubdir, int maxScanDepth) {
        if (skillName == null || skillName.isEmpty()) {
            return false;
        }
        return findSkillDirectoryByName(
                        baseDir, skillName, new ScanOptions(scanSubdir, maxScanDepth))
                .isPresent();
    }

    /**
     * Validates that a resolved path is within the base directory.
     *
     * @param baseDir The base directory to constrain resolution
     * @param skillName The skill name to resolve
     * @return The validated absolute path
     * @throws IllegalArgumentException if the path escapes the base directory
     */
    public static Path validateAndResolvePath(Path baseDir, String skillName) {
        if (skillName == null || skillName.isEmpty()) {
            throw new IllegalArgumentException("Skill name cannot be null or empty");
        }

        Path absoluteBaseDir = baseDir.toAbsolutePath().normalize();
        Path resolvedPath = absoluteBaseDir.resolve(skillName).normalize();

        if (!resolvedPath.startsWith(absoluteBaseDir)) {
            throw new IllegalArgumentException(
                    "Invalid skill name: path traversal detected. Skill name '"
                            + skillName
                            + "' would escape base directory");
        }

        return resolvedPath;
    }

    /**
     * Checks if a directory contains a SKILL.md file.
     *
     * @param dir The directory to check
     * @return true if SKILL.md exists in the directory
     */
    public static boolean hasSkillFile(Path dir) {
        try (Stream<Path> files = Files.walk(dir, 1)) {
            return files.anyMatch(p -> p.getFileName().toString().equals(SKILL_FILE_NAME));
        } catch (IOException e) {
            logger.warn("Failed to check for SKILL.md in directory: {}", dir, e);
            return false;
        }
    }

    /**
     * Recursively deletes a directory and all its contents.
     *
     * @param directory The directory to delete
     * @throws IOException if deletion fails
     */
    public static void deleteDirectory(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }

        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder())
                    .forEach(
                            path -> {
                                try {
                                    Files.delete(path);
                                } catch (IOException e) {
                                    logger.error("Failed to delete: {}", path, e);
                                    throw new RuntimeException("Failed to delete: " + path, e);
                                }
                            });
        }
    }

    /**
     * Registers a shutdown hook to delete the given directory on JVM exit.
     *
     * @param directory The directory to delete at shutdown
     */
    public static Thread registerTempDirectoryCleanup(Path directory) {
        Thread hook =
                new Thread(
                        () -> {
                            try {
                                deleteDirectory(directory);
                                logger.debug(
                                        "Cleaned up temporary directory on shutdown: {}",
                                        directory);
                            } catch (Exception e) {
                                logger.warn(
                                        "Failed to cleanup temp directory on shutdown: {}",
                                        directory,
                                        e);
                            }
                        });
        Runtime.getRuntime().addShutdownHook(hook);
        return hook;
    }

    private static Map<String, String> loadResources(Path skillDir, Path skillFile) {
        Map<String, String> resources = new HashMap<>();
        // Recursive traversal starting from the root directory
        collectResources(skillDir, skillDir, skillFile, resources);
        return resources;
    }

    private static void collectResources(
            Path currentDir, Path skillDir, Path skillFile, Map<String, String> resources) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(currentDir)) {
            for (Path entry : stream) {
                if (Files.isDirectory(entry)) {
                    if (!entry.getFileName().toString().startsWith(".")) {
                        collectResources(entry, skillDir, skillFile, resources);
                    }
                } else {
                    if (isValidResource(entry, skillFile)) {
                        readAndPutResource(entry, skillDir, resources);
                    }
                }
            }
        } catch (IOException e) {
            logger.warn("Failed to open directory: {}", currentDir, e);
        }
    }

    private static void readAndPutResource(
            Path file, Path skillDir, Map<String, String> resources) {
        String relativePath = skillDir.relativize(file).toString().replace('\\', '/');
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            resources.put(relativePath, content);
        } catch (MalformedInputException e) {
            try {
                byte[] bytes = Files.readAllBytes(file);
                String base64 = Base64.getEncoder().encodeToString(bytes);
                resources.put(relativePath, "base64:" + base64);
            } catch (IOException ex) {
                logger.warn("Failed to read binary resource file: {}", file, ex);
            }
        } catch (IOException e) {
            logger.warn("Failed to read resource file: {}", file, e);
        }
    }

    private static boolean isValidResource(Path file, Path skillFile) {
        if (file.equals(skillFile)) {
            return false;
        }

        if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
            return false;
        }

        if (file.getFileName().toString().startsWith(".")) {
            return false;
        }

        try {
            return !Files.isHidden(file);
        } catch (IOException e) {
            logger.warn("Failed to check attributes for file: {}", file, e);
            return true;
        }
    }

    private static Optional<Path> findSkillDirectoryByName(
            Path baseDir, String skillName, ScanOptions options) {
        if (skillName == null || skillName.isEmpty()) {
            return Optional.empty();
        }

        Path selected = null;
        for (Path dir :
                scanSkillDirectories(baseDir, options.scanSubdir(), options.maxScanDepth())) {
            try {
                AgentSkill skill = loadSkillFromDirectory(dir, null, false);
                if (skillName.equals(skill.getName())) {
                    selected = dir;
                }
            } catch (Exception e) {
                logger.warn("Failed to load skill from '{}': {}", dir, e.getMessage());
            }
        }
        return Optional.ofNullable(selected);
    }

    private static Optional<String> readSkillName(Path skillDir) {
        Path skillFile = skillDir.resolve(SKILL_FILE_NAME);
        if (!Files.exists(skillFile)) {
            return Optional.empty();
        }

        try {
            String skillMdContent = Files.readString(skillFile, StandardCharsets.UTF_8);
            ParsedMarkdown parsed = MarkdownSkillParser.parse(skillMdContent);
            Map<String, Object> metadata = parsed.getMetadata();
            Object nameObject = metadata.get("name");
            String name = nameObject != null ? String.valueOf(nameObject) : null;
            if (name == null || name.isEmpty()) {
                logger.warn("Missing skill name in SKILL.md: {}", skillFile);
                return Optional.empty();
            }
            return Optional.of(name);
        } catch (Exception e) {
            logger.warn("Failed to parse SKILL.md: {}", skillFile, e);
            return Optional.empty();
        }
    }
}
