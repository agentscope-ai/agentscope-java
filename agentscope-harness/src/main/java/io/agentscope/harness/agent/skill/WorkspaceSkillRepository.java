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
package io.agentscope.harness.agent.skill;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.AgentSkillRepositoryInfo;
import io.agentscope.core.skill.repository.RuntimeContextSkillRepository;
import io.agentscope.core.skill.util.SkillUtil;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

/**
 * {@link AgentSkillRepository} backed by an {@link AbstractFilesystem}, with lazy resource
 * access via {@link LazyResourceCapable}. Supersedes the legacy
 * {@code FilesystemBackedSkillRepository} + {@code WritableFilesystemSkillRepository} pair:
 * writability is now a constructor parameter rather than a subclass.
 *
 * <p>Skills are discovered by globbing {@code SKILL.md} under {@code skillsRelativeDir}. Only
 * the SKILL.md text is read at registration time; resources (references, scripts, assets) are
 * fetched on demand through {@link #resourcesFor(String, RuntimeContext)} and consumed by the
 * harness skill runtime when {@code load_skill_through_path} misses the in-memory map.
 *
 * <p>Per-user namespacing and sandbox routing are honored transparently because every
 * filesystem call passes the explicitly supplied {@link RuntimeContext}. Context-less operations
 * use the default namespace and never infer a user from another active agent call.
 *
 * <p>Manifest matches are ordered by normalized path. When multiple manifests declare the same
 * skill name, the last match wins consistently for lookup, resources, updates, and deletes,
 * matching the last-entry-wins merge used by {@code HarnessSkillMiddleware}. Roots selected by a
 * discovery are reused by {@link #resourcesFor(String, RuntimeContext)} within the same {@link
 * RuntimeContext} until a mutation invalidates that selection; mutation paths always resolve
 * against the current filesystem.
 *
 * <p>Deletes are non-destructive: skill directories are moved under
 * {@code .archive/<name>-<ts>/} rather than removed, matching the curator's never-delete
 * invariant. Independently discovered descendant skills are reparented to the deleted
 * directory's parent first; a destination collision refuses the whole delete. The skills root
 * itself is never moved.
 */
@SuppressWarnings("deprecation")
public class WorkspaceSkillRepository
        implements RuntimeContextSkillRepository, LazyResourceCapable {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceSkillRepository.class);

    private static final String SKILL_FILE = "SKILL.md";
    private static final String DEFAULT_SOURCE = "workspace";
    private static final String ARCHIVE_PREFIX = ".archive";
    private static final AtomicLong CACHE_KEY_SEQUENCE = new AtomicLong();

    /**
     * Default maximum skill-directory depth. Unlimited preserves the repository's existing recursive
     * discovery behavior.
     */
    public static final int DEFAULT_MAX_SCAN_DEPTH = Integer.MAX_VALUE;

    private final AbstractFilesystem filesystem;
    private final String skillsRelativeDir;

    private final String source;
    private final int maxScanDepth;
    private final String discoveryCacheKey =
            WorkspaceSkillRepository.class.getName()
                    + "#roots#"
                    + CACHE_KEY_SEQUENCE.incrementAndGet();

    private volatile boolean writable;

    /** Per-invocation roots selected during discovery, stored on the RuntimeContext only. */
    private static final class SelectedRoots {
        private final Map<String, String> byName;

        private SelectedRoots(Map<String, String> byName) {
            this.byName = Map.copyOf(byName);
        }
    }

    private record PathMove(String from, String to) {}

    /**
     * Creates a read-only repository scoped to the default namespace; context-less operations
     * resolve to {@link RuntimeContext#empty()} unless a request context is passed explicitly.
     */
    public WorkspaceSkillRepository(AbstractFilesystem filesystem, String skillsRelativeDir) {
        this(filesystem, skillsRelativeDir, null, false);
    }

    /**
     * Creates a writable repository (matches the legacy
     * {@code WritableFilesystemSkillRepository} default), scoped to the default namespace.
     */
    public WorkspaceSkillRepository(
            AbstractFilesystem filesystem, String skillsRelativeDir, String source) {
        this(filesystem, skillsRelativeDir, source, true);
    }

    /**
     * Creates a repository with explicit source and writability, scoped to the default namespace.
     */
    public WorkspaceSkillRepository(
            AbstractFilesystem filesystem,
            String skillsRelativeDir,
            String source,
            boolean writable) {
        this(filesystem, skillsRelativeDir, source, writable, DEFAULT_MAX_SCAN_DEPTH);
    }

    /**
     * Creates a repository with explicit maximum skill-directory depth.
     *
     * <p>The depth counts directory levels below {@code skillsRelativeDir}: a direct child skill is
     * depth {@code 1}. This limit filters manifest discovery; it does not add a depth constraint to
     * the backend's glob traversal.
     *
     * @param filesystem backing filesystem
     * @param skillsRelativeDir directory containing skills
     * @param source custom source identifier, or null for the default
     * @param writable whether write operations are allowed
     * @param maxScanDepth maximum skill-directory depth; must be at least one
     * @throws IllegalArgumentException if maxScanDepth is less than one
     */
    public WorkspaceSkillRepository(
            AbstractFilesystem filesystem,
            String skillsRelativeDir,
            String source,
            boolean writable,
            int maxScanDepth) {
        if (maxScanDepth < 1) {
            throw new IllegalArgumentException("maxScanDepth must be greater than zero");
        }
        this.filesystem = Objects.requireNonNull(filesystem, "filesystem");
        this.skillsRelativeDir = Objects.requireNonNull(skillsRelativeDir, "skillsRelativeDir");
        this.source = (source == null || source.isBlank()) ? DEFAULT_SOURCE : source;
        this.writable = writable;
        this.maxScanDepth = maxScanDepth;
    }

    // =========================================================================
    //  Read path (AgentSkillRepository)
    // =========================================================================

    @Override
    public AgentSkill getSkill(String name) {
        return getSkill(name, RuntimeContext.empty());
    }

    /**
     * Returns the selected skill for the supplied request context. When multiple manifests declare
     * the same skill name, the last one in deterministic path order wins.
     */
    @Override
    public AgentSkill getSkill(String name, RuntimeContext context) {
        if (name == null || name.isBlank()) {
            return null;
        }
        AgentSkill selected = null;
        for (AgentSkill skill : getAllSkills(context)) {
            if (name.equals(skill.getName())) {
                selected = skill;
            }
        }
        return selected;
    }

    @Override
    public List<String> getAllSkillNames() {
        List<AgentSkill> skills = getAllSkills();
        List<String> names = new ArrayList<>(skills.size());
        for (AgentSkill skill : skills) {
            names.add(skill.getName());
        }
        return names;
    }

    @Override
    public List<AgentSkill> getAllSkills() {
        return getAllSkills(RuntimeContext.empty());
    }

    /**
     * Lists skills using the caller's request-scoped context.
     */
    @Override
    public List<AgentSkill> getAllSkills(RuntimeContext context) {
        RuntimeContext ctx = context != null ? context : RuntimeContext.empty();
        List<FileInfo> matches = findManifestMatches(ctx);
        List<AgentSkill> skills = new ArrayList<>(matches.size());
        Map<String, String> selectedRoots = new LinkedHashMap<>();
        for (FileInfo fi : matches) {
            String path = fi.path();
            try {
                ReadResult rr = filesystem.read(ctx, path, 0, 0);
                if (!rr.isSuccess() || rr.fileData() == null || rr.fileData().content() == null) {
                    continue;
                }
                // Resources are intentionally left null here; harness skill runtime resolves
                // them lazily via resourcesFor(name, ctx) so per-call namespace switching is
                // honored without preloading every byte.
                AgentSkill skill =
                        SkillUtil.createFrom(rr.fileData().content(), null, source).toBuilder()
                                .resourcesLoaded(false)
                                .build();
                skills.add(skill);
                selectedRoots.put(skill.getName(), manifestDirectory(path));
            } catch (Exception e) {
                log.warn("Failed to load skill from '{}': {}", path, e.getMessage());
            }
        }
        ctx.put(discoveryCacheKey, SelectedRoots.class, new SelectedRoots(selectedRoots));
        return skills;
    }

    /** Returns manifest matches below the skills root in deterministic path order. */
    private List<FileInfo> findManifestMatches(RuntimeContext ctx) {
        GlobResult glob;
        try {
            glob = filesystem.glob(ctx, SKILL_FILE, skillsRelativeDir);
        } catch (Exception e) {
            log.debug("Filesystem glob for skills failed: {}", e.getMessage());
            return Collections.emptyList();
        }
        if (!glob.isSuccess() || glob.matches() == null || glob.matches().isEmpty()) {
            return Collections.emptyList();
        }

        List<FileInfo> matches = new ArrayList<>(glob.matches().size());
        for (FileInfo fi : glob.matches()) {
            if (fi == null) {
                continue;
            }
            String path = fi.path();
            if (path == null || path.isBlank()) {
                continue;
            }
            String normalized = path.replace('\\', '/');
            if (!SKILL_FILE.equals(normalized.substring(normalized.lastIndexOf('/') + 1))) {
                continue;
            }
            String relative = relativePathBelowBase(path, skillsRelativeDir);
            if (relative == null) {
                log.warn("Skipping skill manifest outside configured skills root: {}", path);
                continue;
            }
            if (hasMetadataAncestor(path, skillsRelativeDir)) {
                continue;
            }
            if (skillDirectoryDepth(relative) > maxScanDepth) {
                continue;
            }
            matches.add(fi);
        }
        matches.sort(Comparator.comparing(fi -> fi.path().replace('\\', '/')));
        return matches;
    }

    /**
     * Resolves an existing skill to the directory containing its manifest by scanning the current
     * filesystem. Returns empty when the current context cannot discover a skill with that name.
     * Mutation paths must use this fresh lookup instead of the read-side discovery cache.
     */
    private Optional<String> findExistingSkillRoot(String skillName, RuntimeContext ctx) {
        if (skillName == null || skillName.isBlank()) {
            return Optional.empty();
        }
        String selectedRoot = null;
        for (FileInfo fi : findManifestMatches(ctx)) {
            try {
                ReadResult rr = filesystem.read(ctx, fi.path(), 0, 0);
                if (!rr.isSuccess() || rr.fileData() == null || rr.fileData().content() == null) {
                    continue;
                }
                AgentSkill skill = SkillUtil.createFrom(rr.fileData().content(), null, source);
                if (skillName.equals(skill.getName())) {
                    selectedRoot = manifestDirectory(fi.path());
                }
            } catch (Exception e) {
                log.debug("Failed to resolve skill root from '{}': {}", fi.path(), e.getMessage());
            }
        }
        return Optional.ofNullable(selectedRoot);
    }

    /**
     * Resolves a skill root for read-side resource access. This is the only consumer of the
     * per-context discovery cache; a cached miss falls back to a fresh scan.
     */
    private Optional<String> findResourceSkillRoot(String skillName, RuntimeContext ctx) {
        if (skillName == null || skillName.isBlank()) {
            return Optional.empty();
        }
        SelectedRoots selected = ctx.get(discoveryCacheKey, SelectedRoots.class);
        if (selected != null) {
            String cachedRoot = selected.byName.get(skillName);
            if (cachedRoot != null) {
                return Optional.of(cachedRoot);
            }
        }
        return findExistingSkillRoot(skillName, ctx);
    }

    private static String manifestDirectory(String manifestPath) {
        String normalized = manifestPath.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        return slash < 0 ? "." : normalized.substring(0, slash);
    }

    private static String parentDirectory(String path) {
        String normalized = path.replace('\\', '/');
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        int slash = normalized.lastIndexOf('/');
        if (slash < 0) {
            return "";
        }
        return slash == 0 ? "/" : normalized.substring(0, slash);
    }

    private static String joinPath(String parent, String child) {
        if (parent.isEmpty()) {
            return child;
        }
        return parent.endsWith("/") ? parent + child : parent + "/" + child;
    }

    private static String pathKey(String path) {
        String normalized = path.replace('\\', '/').replaceAll("/{2,}", "/");
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/") && !normalized.isEmpty()) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return ".".equals(normalized) ? "" : normalized;
    }

    private void invalidateDiscoveryCache(RuntimeContext ctx) {
        ctx.put(discoveryCacheKey, SelectedRoots.class, null);
    }

    @Override
    public boolean skillExists(String skillName) {
        return getSkill(skillName) != null;
    }

    /** Variant of {@link #skillExists(String)} scoped to the supplied request context; {@code null} uses the default namespace. */
    public boolean skillExists(String skillName, RuntimeContext context) {
        return getSkill(skillName, context != null ? context : RuntimeContext.empty()) != null;
    }

    @Override
    public AgentSkillRepositoryInfo getRepositoryInfo() {
        return new AgentSkillRepositoryInfo("filesystem", skillsRelativeDir, writable);
    }

    @Override
    public String getSource() {
        return source;
    }

    @Override
    public boolean isWriteable() {
        return writable;
    }

    @Override
    public void setWriteable(boolean writeable) {
        this.writable = writeable;
    }

    // =========================================================================
    //  Lazy resources (LazyResourceCapable)
    // =========================================================================

    @Override
    public SkillResources resourcesFor(String skillName, RuntimeContext ctx) {
        if (skillName == null || skillName.isBlank()) {
            return SkillResources.empty();
        }
        RuntimeContext effectiveCtx = ctx != null ? ctx : RuntimeContext.empty();
        String skillRoot =
                findResourceSkillRoot(skillName, effectiveCtx)
                        .orElseGet(() -> skillDirRelative(skillName));
        return new FilesystemSkillResources(filesystem, skillRoot, effectiveCtx);
    }

    // =========================================================================
    //  Write path (save / delete)
    // =========================================================================

    @Override
    public boolean save(List<AgentSkill> skills, boolean force) {
        return save(skills, force, null);
    }

    /** Variant of {@link #save(List, boolean)} scoped to the supplied request context; {@code null} uses the default namespace. */
    public boolean save(List<AgentSkill> skills, boolean force, RuntimeContext context) {
        if (!writable) {
            log.warn("WorkspaceSkillRepository is currently read-only; save() ignored");
            return false;
        }
        if (skills == null || skills.isEmpty()) {
            return false;
        }
        RuntimeContext ctx = context != null ? context : RuntimeContext.empty();
        boolean allOk = true;
        for (AgentSkill skill : skills) {
            if (skill == null || skill.getName() == null || skill.getName().isBlank()) {
                allOk = false;
                continue;
            }
            Optional<String> existingRoot = findExistingSkillRoot(skill.getName(), ctx);
            if (!force && existingRoot.isPresent()) {
                log.debug("Skill '{}' already exists; skipping (force=false)", skill.getName());
                allOk = false;
                continue;
            }
            try {
                writeSkill(
                        skill,
                        ctx,
                        existingRoot.orElseGet(() -> skillDirRelative(skill.getName())));
                invalidateDiscoveryCache(ctx);
            } catch (Exception e) {
                log.warn("Failed to save skill '{}': {}", skill.getName(), e.getMessage());
                allOk = false;
            }
        }
        return allOk;
    }

    @Override
    public boolean delete(String skillName) {
        return delete(skillName, null);
    }

    /** Variant of {@link #delete(String)} scoped to the supplied request context; {@code null} uses the default namespace. */
    public boolean delete(String skillName, RuntimeContext context) {
        if (!writable) {
            log.warn("WorkspaceSkillRepository is currently read-only; delete() ignored");
            return false;
        }
        if (skillName == null || skillName.isBlank()) {
            return false;
        }
        RuntimeContext ctx = context != null ? context : RuntimeContext.empty();
        Optional<String> existingRoot = findExistingSkillRoot(skillName, ctx);
        if (existingRoot.isEmpty()) {
            return false;
        }
        String src = existingRoot.get();
        if (pathKey(src).equals(pathKey(skillsRelativeDir))) {
            log.warn("Refusing to archive repository root '{}' for skill '{}'", src, skillName);
            return false;
        }

        List<PathMove> reparentMoves = planDescendantMoves(src, ctx);
        if (reparentMoves == null) {
            return false;
        }
        String archiveDest = archiveDestRelative(skillName);
        if (filesystem.exists(ctx, archiveDest)) {
            log.warn("Archive destination already exists: {}", archiveDest);
            return false;
        }

        List<PathMove> completed = new ArrayList<>();
        for (PathMove move : reparentMoves) {
            if (!moveForDelete(ctx, move.from(), move.to(), completed)) {
                return rollbackOrThrow(ctx, completed, skillName);
            }
        }
        if (!moveForDelete(ctx, src, archiveDest, completed)) {
            return rollbackOrThrow(ctx, completed, skillName);
        }
        invalidateDiscoveryCache(ctx);
        return true;
    }

    /**
     * Plans moves for the outermost discovered skill roots below {@code src}. Returns {@code null}
     * when a destination already exists or another conflict prevents the whole delete.
     */
    private List<PathMove> planDescendantMoves(String src, RuntimeContext ctx) {
        String srcKey = pathKey(src);
        List<String> candidates = new ArrayList<>();
        for (FileInfo fi : findManifestMatches(ctx)) {
            try {
                ReadResult rr = filesystem.read(ctx, fi.path(), 0, 0);
                if (!rr.isSuccess() || rr.fileData() == null || rr.fileData().content() == null) {
                    continue;
                }
                SkillUtil.createFrom(rr.fileData().content(), null, source);
                String root = manifestDirectory(fi.path());
                if (pathKey(root).startsWith(srcKey + "/")) {
                    candidates.add(root);
                }
            } catch (Exception e) {
                log.debug(
                        "Failed to inspect descendant skill at '{}': {}",
                        fi.path(),
                        e.getMessage());
            }
        }
        candidates.sort(Comparator.comparingInt(root -> pathKey(root).length()));

        List<String> outermost = new ArrayList<>();
        for (String candidate : candidates) {
            String candidateKey = pathKey(candidate);
            boolean nested = false;
            for (String selected : outermost) {
                if (candidateKey.startsWith(pathKey(selected) + "/")) {
                    nested = true;
                    break;
                }
            }
            if (!nested) {
                outermost.add(candidate);
            }
        }

        String parent = parentDirectory(src);
        List<PathMove> moves = new ArrayList<>();
        for (String descendant : outermost) {
            String relative = pathKey(descendant).substring(srcKey.length() + 1);
            String dest = joinPath(parent, relative);
            for (PathMove existing : moves) {
                if (pathKey(existing.to()).equals(pathKey(dest))) {
                    log.warn("Duplicate reparent destination for '{}'", dest);
                    return null;
                }
            }
            if (filesystem.exists(ctx, dest)) {
                log.warn("Cannot delete skill: reparent destination already exists: {}", dest);
                return null;
            }
            moves.add(new PathMove(descendant, dest));
        }
        return moves;
    }

    private boolean moveForDelete(
            RuntimeContext ctx, String from, String to, List<PathMove> completed) {
        try {
            WriteResult result = filesystem.move(ctx, from, to);
            if (result == null || !result.isSuccess()) {
                log.warn(
                        "Failed to move '{}' to '{}' while deleting a skill: {}",
                        from,
                        to,
                        result == null ? "no result" : result.error());
                return false;
            }
            completed.add(new PathMove(from, to));
            return true;
        } catch (Exception e) {
            log.warn(
                    "Failed to move '{}' to '{}' while deleting a skill: {}",
                    from,
                    to,
                    e.getMessage());
            return false;
        }
    }

    private boolean rollbackOrThrow(
            RuntimeContext ctx, List<PathMove> completed, String skillName) {
        boolean rollbackSucceeded = true;
        for (int i = completed.size() - 1; i >= 0; i--) {
            PathMove move = completed.get(i);
            try {
                WriteResult result = filesystem.move(ctx, move.to(), move.from());
                if (result == null || !result.isSuccess()) {
                    rollbackSucceeded = false;
                    log.error(
                            "Failed to roll back '{}' to '{}' while deleting skill '{}': {}",
                            move.to(),
                            move.from(),
                            skillName,
                            result == null ? "no result" : result.error());
                }
            } catch (Exception e) {
                rollbackSucceeded = false;
                log.error(
                        "Failed to roll back '{}' to '{}' while deleting skill '{}': {}",
                        move.to(),
                        move.from(),
                        skillName,
                        e.getMessage());
            }
        }
        if (!rollbackSucceeded) {
            invalidateDiscoveryCache(ctx);
            throw new IllegalStateException(
                    "Failed to roll back workspace skill delete for '" + skillName + "'");
        }
        return false;
    }

    // =========================================================================
    //  Sub-file operations (used by SkillManageTool for write_file / remove_file / patch)
    // =========================================================================

    /**
     * Reads a single raw file under {@code <skillsRelativeDir>/<skillName>/<relPath>}.
     * Returns {@code null} when the file does not exist or read fails.
     */
    public String readSkillFile(String skillName, String relPath) {
        return readSkillFile(skillName, relPath, null);
    }

    /** Variant of {@link #readSkillFile(String, String)} scoped to the supplied request context; {@code null} uses the default namespace. */
    public String readSkillFile(String skillName, String relPath, RuntimeContext context) {
        if (skillName == null || skillName.isBlank() || relPath == null || relPath.isBlank()) {
            return null;
        }
        RuntimeContext ctx = context != null ? context : RuntimeContext.empty();
        String path = resolveSkillRoot(skillName, ctx) + "/" + relPath;
        try {
            ReadResult rr = filesystem.read(ctx, path, 0, 0);
            if (rr.isSuccess() && rr.fileData() != null) {
                return rr.fileData().content();
            }
        } catch (Exception e) {
            log.debug("readSkillFile({}, {}) failed: {}", skillName, relPath, e.getMessage());
        }
        return null;
    }

    /**
     * Writes (or overwrites) a single raw file under {@code <skillsRelativeDir>/<skillName>/<relPath>}.
     * Caller is responsible for validating {@code relPath} (allowed subdirs, path traversal,
     * size limits). Returns {@code true} on success.
     */
    public boolean writeSkillFile(String skillName, String relPath, String content) {
        return writeSkillFile(skillName, relPath, content, null);
    }

    /** Variant of {@link #writeSkillFile(String, String, String)} scoped to the supplied request context; {@code null} uses the default namespace. */
    public boolean writeSkillFile(
            String skillName, String relPath, String content, RuntimeContext context) {
        if (!writable) {
            return false;
        }
        if (skillName == null
                || skillName.isBlank()
                || relPath == null
                || relPath.isBlank()
                || content == null) {
            return false;
        }
        RuntimeContext ctx = context != null ? context : RuntimeContext.empty();
        String path = resolveSkillRoot(skillName, ctx) + "/" + relPath;
        try {
            filesystem.uploadFiles(
                    ctx,
                    List.of(
                            new AbstractMap.SimpleImmutableEntry<>(
                                    path, content.getBytes(StandardCharsets.UTF_8))));
            invalidateDiscoveryCache(ctx);
            return true;
        } catch (Exception e) {
            log.warn("writeSkillFile({}, {}) failed: {}", skillName, relPath, e.getMessage());
            return false;
        }
    }

    /**
     * Deletes a single raw file under {@code <skillsRelativeDir>/<skillName>/<relPath>}.
     * Idempotent: missing files are treated as success.
     */
    public boolean deleteSkillFile(String skillName, String relPath) {
        return deleteSkillFile(skillName, relPath, null);
    }

    /** Variant of {@link #deleteSkillFile(String, String)} scoped to the supplied request context; {@code null} uses the default namespace. */
    public boolean deleteSkillFile(String skillName, String relPath, RuntimeContext context) {
        if (!writable) {
            return false;
        }
        if (skillName == null || skillName.isBlank() || relPath == null || relPath.isBlank()) {
            return false;
        }
        RuntimeContext ctx = context != null ? context : RuntimeContext.empty();
        String path = resolveSkillRoot(skillName, ctx) + "/" + relPath;
        try {
            WriteResult r = filesystem.delete(ctx, path);
            if (r.isSuccess()) {
                invalidateDiscoveryCache(ctx);
            }
            return r.isSuccess();
        } catch (Exception e) {
            log.warn("deleteSkillFile({}, {}) failed: {}", skillName, relPath, e.getMessage());
            return false;
        }
    }

    /** Returns the relative skill root path, resolving nested discovered skills in the default namespace. */
    public String resolveSkillRoot(String skillName) {
        return resolveSkillRoot(skillName, RuntimeContext.empty());
    }

    /**
     * Returns the relative skill root path for callers building sub-paths, including nested skills
     * discovered in the supplied request context. This always resolves against the current
     * filesystem rather than reusing the read-side discovery cache.
     */
    public String resolveSkillRoot(String skillName, RuntimeContext context) {
        RuntimeContext ctx = context != null ? context : RuntimeContext.empty();
        return findExistingSkillRoot(skillName, ctx).orElseGet(() -> skillDirRelative(skillName));
    }

    // =========================================================================
    //  Accessors (used by harness skill runtime and supporting code)
    // =========================================================================

    public AbstractFilesystem filesystem() {
        return filesystem;
    }

    public String skillsRelativeDir() {
        return skillsRelativeDir;
    }

    /** Maximum skill-directory depth relative to {@link #skillsRelativeDir()}. */
    public int getMaxScanDepth() {
        return maxScanDepth;
    }

    // =========================================================================
    //  Internals
    // =========================================================================

    private void writeSkill(AgentSkill skill, RuntimeContext ctx, String skillDir) {
        String skillMd = toMarkdown(skill);
        String skillMdPath = skillDir + "/" + SKILL_FILE;

        List<Map.Entry<String, byte[]>> uploads = new ArrayList<>();
        uploads.add(
                new AbstractMap.SimpleImmutableEntry<>(
                        skillMdPath, skillMd.getBytes(StandardCharsets.UTF_8)));

        Map<String, String> resources = skill.getResources();
        if (resources != null) {
            for (Map.Entry<String, String> entry : resources.entrySet()) {
                String relPath = entry.getKey();
                String content = entry.getValue();
                if (relPath == null || relPath.isBlank() || content == null) {
                    continue;
                }
                if (relPath.startsWith("/") || relPath.contains("..")) {
                    log.warn(
                            "Skipping resource with unsafe path '{}' in skill '{}'",
                            relPath,
                            skill.getName());
                    continue;
                }
                String targetPath = skillDir + "/" + relPath;
                uploads.add(
                        new AbstractMap.SimpleImmutableEntry<>(
                                targetPath, content.getBytes(StandardCharsets.UTF_8)));
            }
        }

        filesystem.uploadFiles(ctx, uploads);
    }

    private String skillDirRelative(String name) {
        return skillsRelativeDir + "/" + name;
    }

    private String archiveDestRelative(String name) {
        String ts =
                DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
                        .withZone(ZoneOffset.UTC)
                        .format(Instant.now());
        return skillsRelativeDir + "/" + ARCHIVE_PREFIX + "/" + name + "-" + ts;
    }

    /**
     * Reassemble a skill back into a markdown document with YAML frontmatter. The reverse of
     * {@code MarkdownSkillParser}, tolerant of whatever scalar/list/map metadata the
     * {@link AgentSkill} carries.
     */
    static String toMarkdown(AgentSkill skill) {
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        Yaml yaml = new Yaml(options);

        LinkedHashMap<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("name", skill.getName());
        ordered.put("description", skill.getDescription());
        Map<String, Object> meta = skill.getMetadata();
        if (meta != null) {
            for (Map.Entry<String, Object> e : meta.entrySet()) {
                String k = e.getKey();
                if ("name".equals(k) || "description".equals(k)) {
                    continue;
                }
                ordered.put(k, e.getValue());
            }
        }

        String fm = yaml.dump(ordered).trim();
        String body = skill.getSkillContent() != null ? skill.getSkillContent() : "";
        return "---\n" + fm + "\n---\n" + body;
    }

    /**
     * Returns {@code true} when the path represents a skill living inside a metadata subtree
     * (e.g. {@code _drafts/}, {@code .archive/}, {@code .audit/}, {@code .backups/}) anywhere
     * under {@code base}. Any relative path segment starting with {@code _} or {@code .}
     * identifies a metadata directory.
     *
     * <p>Special-cases {@code base == "."} and {@code base == ""}: in those cases the whole path
     * is treated as relative to the workspace root.
     *
     * <p>Backend-agnostic: works on absolute paths (LocalFilesystem default), virtual paths,
     * and namespaced paths alike, because it matches a substring rather than relying on the
     * path being relative to the search root.
     */
    static boolean hasMetadataAncestor(String path, String base) {
        String relative = relativePathBelowBase(path, base);
        if (relative == null) {
            return false;
        }
        for (String segment : relative.split("/")) {
            if (!segment.isEmpty() && (segment.charAt(0) == '_' || segment.charAt(0) == '.')) {
                return true;
            }
        }
        return false;
    }

    /** Returns the slash-normalized path below {@code base}, or null when it is not under it. */
    private static String relativePathBelowBase(String path, String base) {
        if (path == null || base == null) {
            return null;
        }
        String normalized = pathKey(path);
        String b = pathKey(base);
        if (b.isEmpty()) {
            return normalized;
        }
        if (normalized.startsWith(b + "/")) {
            return normalized.substring(b.length() + 1);
        }
        String marker = "/" + b + "/";
        int idx = ("/" + normalized).indexOf(marker);
        if (idx >= 0) {
            return ("/" + normalized).substring(idx + marker.length());
        }
        return null;
    }

    /**
     * Counts skill-directory levels below the skills root, excluding the manifest filename.
     * A direct child skill has depth 1.
     */
    private static int skillDirectoryDepth(String relativeManifestPath) {
        int slash = relativeManifestPath.lastIndexOf('/');
        if (slash < 0) {
            return 0;
        }
        int depth = 0;
        for (String segment : relativeManifestPath.substring(0, slash).split("/")) {
            if (!segment.isEmpty() && !".".equals(segment)) {
                depth++;
            }
        }
        return depth;
    }

    // =========================================================================
    //  Lazy resource accessor implementation
    // =========================================================================

    private static final class FilesystemSkillResources implements SkillResources {

        private final AbstractFilesystem fs;
        private final String skillDir;
        private final RuntimeContext capturedCtx;

        FilesystemSkillResources(AbstractFilesystem fs, String skillDir, RuntimeContext ctx) {
            this.fs = fs;
            this.skillDir = skillDir;
            this.capturedCtx = ctx;
        }

        @Override
        public Optional<String> read(String relativePath) {
            String safe = sanitize(relativePath);
            if (safe == null) {
                return Optional.empty();
            }
            try {
                ReadResult r = fs.read(capturedCtx, skillDir + "/" + safe, 0, 0);
                if (r.isSuccess() && r.fileData() != null && r.fileData().content() != null) {
                    return Optional.of(r.fileData().content());
                }
            } catch (Exception e) {
                log.debug("SkillResources.read({}) failed: {}", relativePath, e.getMessage());
            }
            return Optional.empty();
        }

        @Override
        public Optional<byte[]> readBinary(String relativePath) {
            String safe = sanitize(relativePath);
            if (safe == null) {
                return Optional.empty();
            }
            String full = skillDir + "/" + safe;
            try {
                List<FileDownloadResponse> resps = fs.downloadFiles(capturedCtx, List.of(full));
                if (resps == null || resps.isEmpty()) {
                    return Optional.empty();
                }
                FileDownloadResponse resp = resps.get(0);
                if (resp != null && resp.isSuccess() && resp.content() != null) {
                    return Optional.of(resp.content());
                }
            } catch (Exception e) {
                log.debug("SkillResources.readBinary({}) failed: {}", relativePath, e.getMessage());
            }
            return Optional.empty();
        }

        @Override
        public List<String> list() {
            try {
                GlobResult g = fs.glob(capturedCtx, "**/*", skillDir);
                if (!g.isSuccess() || g.matches() == null || g.matches().isEmpty()) {
                    return Collections.emptyList();
                }
                List<String> rels = new ArrayList<>(g.matches().size());
                for (FileInfo fi : g.matches()) {
                    if (fi == null || fi.path() == null || fi.isDirectory()) {
                        continue;
                    }
                    String rel = relativeTo(fi.path(), skillDir);
                    if (rel == null || rel.isBlank() || SKILL_FILE.equals(rel)) {
                        continue;
                    }
                    rels.add(rel);
                }
                Collections.sort(rels);
                return rels;
            } catch (Exception e) {
                log.debug("SkillResources.list() failed: {}", e.getMessage());
                return Collections.emptyList();
            }
        }

        private static String sanitize(String relativePath) {
            if (relativePath == null || relativePath.isBlank()) {
                return null;
            }
            String s = relativePath.replace('\\', '/');
            if (s.startsWith("/") || s.contains("..")) {
                return null;
            }
            return s;
        }

        /**
         * Strips {@code skillDir} prefix from {@code path}, handling absolute / virtual /
         * namespaced stores uniformly by matching the last occurrence of the directory
         * marker.
         */
        private static String relativeTo(String path, String skillDir) {
            String normPath = path.replace('\\', '/');
            String normDir = skillDir.replace('\\', '/');
            if (normDir.startsWith("/")) {
                normDir = normDir.substring(1);
            }
            if (normDir.endsWith("/")) {
                normDir = normDir.substring(0, normDir.length() - 1);
            }
            String marker = "/" + normDir + "/";
            int idx = normPath.lastIndexOf(marker);
            if (idx >= 0) {
                return normPath.substring(idx + marker.length());
            }
            String prefix = normDir + "/";
            if (normPath.startsWith(prefix)) {
                return normPath.substring(prefix.length());
            }
            return normPath;
        }
    }
}
