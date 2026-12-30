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
package io.agentscope.core.skill.repository;

import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.util.SkillFileSystemHelper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * File system based implementation of AgentSkillRepository.
 *
 * <p>This repository stores skills in a local file system directory structure where each skill
 * is stored in its own subdirectory containing a SKILL.md file and optional resource files.
 *
 * <p>Directory structure:
 * <pre>{@code
 * baseDir/
 * ├── skill-name-1/
 * │   ├── SKILL.md          # Required: Entry file with YAML frontmatter
 * │   ├── references/       # Optional: Reference documentation
 * │   ├── examples/         # Optional: Example files
 * │   └── scripts/          # Optional: Script files
 * └── skill-name-2/
 *     └── SKILL.md
 * }</pre>
 *
 * <p>Example usage:
 * <pre>{@code
 * Path baseDir = Paths.get("/path/to/skills");
 * FileSystemSkillRepository repo = new FileSystemSkillRepository(baseDir);
 * AgentSkill skill = repo.getSkill("my-skill");
 * }</pre>
 *
 */
public class FileSystemSkillRepository implements AgentSkillRepository {

    private static final Logger logger = LoggerFactory.getLogger(FileSystemSkillRepository.class);
    public static final int DEFAULT_MAX_SCAN_DEPTH = SkillFileSystemHelper.DEFAULT_MAX_SCAN_DEPTH;

    private final Path baseDir;
    private final String source;
    private boolean writeable;

    /**
     * When {@code true}, only SKILL.md is read into memory by {@link #getAllSkills()};
     * referenced support files are left out and consumers resolve them on demand through the
     * skill's {@code originDir}. Defaults to {@code false} to preserve historical behaviour
     * for callers that still inspect {@code skill.getResources()}.
     */
    private final boolean lazy;

    /** Whether {@link #getAllSkills()} scans nested category directories. */
    private final boolean scanSubdir;

    /** Maximum depth below {@code baseDir} at which a skill root may be found. */
    private final int maxScanDepth;

    /**
     * Memoises (skillDirAbsolutePath → snapshot) so that repeated {@link #getAllSkills()} calls
     * skip the {@code readString} of any SKILL.md whose mtime + size are unchanged.
     */
    private final Map<Path, Snapshot> skillCache = new ConcurrentHashMap<>();

    public FileSystemSkillRepository(Path baseDir) {
        this(baseDir, true, null, false, false, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Creates a FileSystemSkillRepository with the specified base directory.
     *
     * @param baseDir The base directory containing skill subdirectories (must not be null)
     * @param writeable Whether the repository supports write operations
     * @throws IllegalArgumentException if baseDir is null, doesn't exist, is not a directory,
     *                                  or is empty
     */
    public FileSystemSkillRepository(Path baseDir, boolean writeable) {
        this(baseDir, writeable, null, false, false, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Creates a FileSystemSkillRepository with the specified base directory and source.
     *
     * @param baseDir The base directory containing skill subdirectories (must not be null)
     * @param writeable Whether the repository supports write operations
     * @param source The custom source identifier for skills (null to use default)
     * @throws IllegalArgumentException if baseDir is null, doesn't exist, is not a directory,
     *                                  or is empty
     */
    public FileSystemSkillRepository(Path baseDir, boolean writeable, String source) {
        this(baseDir, writeable, source, false, false, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Creates a FileSystemSkillRepository with explicit lazy mode.
     *
     * @param baseDir The base directory containing skill subdirectories (must not be null)
     * @param writeable Whether the repository supports write operations
     * @param source The custom source identifier for skills (null to use default)
     * @param lazy when {@code true}, support files are NOT pre-loaded; consumers must resolve
     *     them via the skill's {@code originDir}. Use this together with a
     *     {@code load_skill_through_path} disk-fallback for large skill libraries
     * @throws IllegalArgumentException if baseDir is null, doesn't exist, is not a directory,
     *                                  or is empty
     */
    public FileSystemSkillRepository(Path baseDir, boolean writeable, String source, boolean lazy) {
        this(baseDir, writeable, source, lazy, false, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Creates a FileSystemSkillRepository with optional recursive skill discovery.
     *
     * @param baseDir The base directory containing skill directories (must not be null)
     * @param writeable Whether the repository supports write operations
     * @param source The custom source identifier for skills (null to use default)
     * @param lazy when {@code true}, support files are NOT pre-loaded
     * @param scanSubdir when {@code true}, search nested category directories for skills
     * @throws IllegalArgumentException if baseDir is invalid
     */
    public FileSystemSkillRepository(
            Path baseDir, boolean writeable, String source, boolean lazy, boolean scanSubdir) {
        this(baseDir, writeable, source, lazy, scanSubdir, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Creates a FileSystemSkillRepository with explicit recursive scan options.
     *
     * @param baseDir The base directory containing skill directories (must not be null)
     * @param writeable Whether the repository supports write operations
     * @param source The custom source identifier for skills (null to use default)
     * @param lazy when {@code true}, support files are NOT pre-loaded
     * @param scanSubdir when {@code true}, search nested category directories for skills
     * @param maxScanDepth maximum depth of a skill directory below {@code baseDir}
     * @throws IllegalArgumentException if baseDir is invalid or maxScanDepth is less than one
     */
    public FileSystemSkillRepository(
            Path baseDir,
            boolean writeable,
            String source,
            boolean lazy,
            boolean scanSubdir,
            int maxScanDepth) {
        if (maxScanDepth < 1) {
            throw new IllegalArgumentException("maxScanDepth must be greater than zero");
        }
        this.writeable = writeable;
        this.source = source;
        this.lazy = lazy;
        this.scanSubdir = scanSubdir;
        this.maxScanDepth = maxScanDepth;
        if (baseDir == null) {
            throw new IllegalArgumentException("Base directory cannot be null");
        }

        // Convert to absolute path and normalize
        this.baseDir = baseDir.toAbsolutePath().normalize();

        // Validate directory exists
        if (!Files.exists(this.baseDir)) {
            throw new IllegalArgumentException("Base directory does not exist: " + this.baseDir);
        }

        // Validate it's a directory
        if (!Files.isDirectory(this.baseDir)) {
            throw new IllegalArgumentException(
                    "Base directory is not a directory: " + this.baseDir);
        }

        logger.info(
                "FileSystemSkillRepository initialized [baseDir={}, lazy={}, scanSubdir={},"
                        + " maxScanDepth={}]",
                this.baseDir,
                lazy,
                scanSubdir,
                maxScanDepth);
    }

    /** Whether this repository only reads SKILL.md and defers support-file loading. */
    public boolean isLazy() {
        return lazy;
    }

    /** Whether this repository scans nested category directories for skills. */
    public boolean isScanSubdir() {
        return scanSubdir;
    }

    /** Maximum skill-directory depth used when recursive scanning is enabled. */
    public int getMaxScanDepth() {
        return maxScanDepth;
    }

    @Override
    public AgentSkill getSkill(String name) {
        // Single-skill lookup is rare on the hot path; just go through the same cache by
        // running getAllSkills(), and pick the last matching one. This keeps mtime invalidation
        // logic in one place and follows the middleware's last-entry-wins selection.
        if (name == null || name.isEmpty()) {
            return null;
        }
        AgentSkill selected = null;
        for (AgentSkill skill : getAllSkills()) {
            if (name.equals(skill.getName())) {
                selected = skill;
            }
        }
        if (selected != null) {
            return selected;
        }
        // Fallback path for cases where a skill was just written and the cache hasn't seen
        // it: read directly. Honour the lazy flag.
        return SkillFileSystemHelper.loadSkill(
                baseDir, name, getSource(), !lazy, scanSubdir, maxScanDepth);
    }

    @Override
    public List<String> getAllSkillNames() {
        return SkillFileSystemHelper.getAllSkillNames(baseDir, scanSubdir, maxScanDepth);
    }

    @Override
    public List<AgentSkill> getAllSkills() {
        List<AgentSkill> out = new ArrayList<>();
        Set<Path> seenDirs = new HashSet<>();
        for (Path dir :
                SkillFileSystemHelper.scanSkillDirectories(baseDir, scanSubdir, maxScanDepth)) {
            Path skillFile = dir.resolve("SKILL.md");
            Path key = dir.toAbsolutePath().normalize();
            seenDirs.add(key);
            try {
                BasicFileAttributes attrs =
                        Files.readAttributes(skillFile, BasicFileAttributes.class);
                long mtime = attrs.lastModifiedTime().toMillis();
                long size = attrs.size();
                Snapshot cached = skillCache.get(key);
                if (cached != null && cached.mtime == mtime && cached.size == size) {
                    out.add(cached.skill);
                    continue;
                }
                AgentSkill skill =
                        SkillFileSystemHelper.loadSkillFromDirectory(dir, getSource(), !lazy);
                skillCache.put(key, new Snapshot(mtime, size, skill));
                out.add(skill);
            } catch (IOException e) {
                logger.warn("Failed to stat SKILL.md for '{}': {}", dir, e.getMessage(), e);
            } catch (Exception e) {
                logger.warn("Failed to load skill from '{}': {}", dir, e.getMessage(), e);
            }
        }
        // Evict entries whose backing directory disappeared between calls so the cache does
        // not pin removed skills.
        skillCache.keySet().retainAll(seenDirs);
        return out;
    }

    /** Cache entry pairing the SKILL.md mtime/size with the parsed AgentSkill. */
    private record Snapshot(long mtime, long size, AgentSkill skill) {}

    @Override
    public boolean save(List<AgentSkill> skills, boolean force) {
        if (skills == null || skills.isEmpty()) {
            return false;
        }

        if (!writeable) {
            logger.warn("Cannot save skills: repository is read-only");
            return false;
        }

        boolean ok =
                SkillFileSystemHelper.saveSkills(baseDir, skills, force, scanSubdir, maxScanDepth);
        skillCache.clear();
        return ok;
    }

    @Override
    public boolean delete(String skillName) {
        if (!writeable) {
            logger.warn("Cannot delete skill: repository is read-only");
            return false;
        }

        boolean ok =
                SkillFileSystemHelper.deleteSkill(baseDir, skillName, scanSubdir, maxScanDepth);
        skillCache.clear();
        return ok;
    }

    @Override
    public boolean skillExists(String skillName) {
        return SkillFileSystemHelper.skillExists(baseDir, skillName, scanSubdir, maxScanDepth);
    }

    @Override
    public AgentSkillRepositoryInfo getRepositoryInfo() {
        return new AgentSkillRepositoryInfo("filesystem", baseDir.toString(), writeable);
    }

    @Override
    public String getSource() {
        return source != null ? source : "filesystem-" + buildDefaultSourceSuffix();
    }

    private String buildDefaultSourceSuffix() {
        Path fileName = baseDir.getFileName();
        Path parent = baseDir.getParent();

        if (fileName == null) {
            return "unknown";
        }

        if (parent == null || parent.getFileName() == null) {
            return fileName.toString();
        }

        return parent.getFileName() + "_" + fileName;
    }

    @Override
    public void setWriteable(boolean writeable) {
        this.writeable = writeable;
    }

    @Override
    public boolean isWriteable() {
        return writeable;
    }
}
