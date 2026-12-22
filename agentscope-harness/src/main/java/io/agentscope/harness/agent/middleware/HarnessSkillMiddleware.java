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
package io.agentscope.harness.agent.middleware;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.CapabilitySurface;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.SkillFilter;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.RuntimeContextSkillRepository;
import io.agentscope.core.skill.util.SkillFileSystemHelper;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.context.ContextItem;
import io.agentscope.harness.agent.context.HarnessContextBuilder;
import io.agentscope.harness.agent.context.WorkspaceContextMaterials;
import io.agentscope.harness.agent.skill.LazyResourceCapable;
import io.agentscope.harness.agent.skill.SkillResources;
import io.agentscope.harness.agent.skill.curator.SkillVisibilityFilter;
import io.agentscope.harness.agent.skill.runtime.HarnessSkillEntry;
import io.agentscope.harness.agent.skill.runtime.MarketplaceStager;
import io.agentscope.harness.agent.skill.runtime.MarketplaceStager.RepoBound;
import io.agentscope.harness.agent.skill.runtime.MarketplaceStager.StageResult;
import io.agentscope.harness.agent.skill.runtime.ShellPathPolicy;
import io.agentscope.harness.agent.skill.runtime.SkillCatalog;
import io.agentscope.harness.agent.skill.runtime.SkillLoadTool;
import io.agentscope.harness.agent.skill.runtime.SkillRuntime;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Harness-native skill middleware. Replaces the legacy {@code DynamicSkillMiddleware} subclass
 * with a standalone implementation that owns a {@link SkillRuntime}.
 *
 * <p>Per {@code onSystemPrompt} pass:
 *
 * <ol>
 *   <li>Resolve the current {@link RuntimeContext} from the agent.
 *   <li>Iterate repositories low-to-high priority and merge by {@code AgentSkill.name} (later
 *       wins).
 *   <li>Apply the optional {@link SkillVisibilityFilter}.
 *   <li>Stage Layer-1/Layer-2 marketplace skills' resources into
 *       {@code <wsRoot>/.skills-cache/<source-ns>/<skill>/} via {@link MarketplaceStager}.
 *   <li>Build a {@link SkillCatalog} of {@link HarnessSkillEntry} (with lazy resources and
 *       resolved {@code filesRoot}).
 *   <li>Bind the catalog to the current {@link RuntimeContext} through {@link SkillRuntime}, which
 *       also (idempotently) registers {@code load_skill_through_path} on the runtime toolkit.
 *   <li>Render the {@code <available_skills>} block as request-only material in
 *       {@code WorkspaceContextMaterials}. The context builder places it independently of
 *       system instructions and other runtime material.
 * </ol>
 *
 * <p><b>Toolkit note:</b> construction registers the load tool as ungrouped before {@link
 * io.agentscope.core.ReActAgent ReActAgent} copies the toolkit, so persisted sessions with an empty
 * active-group list still see it. Each system-prompt pass also verifies the live toolkit, so direct
 * middleware usage remains supported.
 */
@SuppressWarnings("deprecation")
public class HarnessSkillMiddleware implements HarnessRuntimeMiddleware {

    private static final Logger log = LoggerFactory.getLogger(HarnessSkillMiddleware.class);

    private final List<AgentSkillRepository> repositories;
    private final SkillFilter builderFilter;
    private final SkillVisibilityFilter visibilityFilter;
    private final MarketplaceStager stager;
    private final ShellPathPolicy shellPathPolicy;
    private final SkillRuntime runtime;
    private final Map<AgentSkillRepository, String> sourceNamespaces;
    private final Map<String, RepoBound> frozenSkills;
    private final Map<AgentSkillRepository, List<AgentSkill>> frozenRepositories;
    private final AgentSkillRepository scopedWorkspaceRepository;
    private IsolationScope isolationScope;

    /**
     * Per-call cache scope, mirroring the identity {@link IsolationScope} already applies to
     * runtime data. Calls that share a scope share a {@code .skills-cache} subtree, and only
     * those calls can sweep it — which is what makes one call's visible-skill white-list
     * authoritative for everything the sweep can reach.
     */
    private String scopeKeyFor(RuntimeContext ctx) {
        IsolationScope scope = isolationScope != null ? isolationScope : IsolationScope.USER;
        return switch (scope) {
            case USER -> {
                String uid = ctx != null ? ctx.getUserId() : null;
                if (uid != null && !uid.isBlank()) {
                    yield uid;
                }
                // Mirrors IsolationScope.USER's documented fall back to the session identity.
                // null means "no identity to key on" and is distinct from an identity that
                // happens to be spelled like the stager's shared bucket.
                String sid = ctx != null ? ctx.getSessionId() : null;
                yield sid != null && !sid.isBlank() ? sid : null;
            }
            case SESSION -> {
                String sid = ctx != null ? ctx.getSessionId() : null;
                yield sid != null && !sid.isBlank() ? sid : null;
            }
            // The workspace is already per-agent, so these need no further separation.
            case AGENT, GLOBAL -> null;
        };
    }

    public HarnessSkillMiddleware(List<AgentSkillRepository> repositories, Toolkit toolkit) {
        this(repositories, toolkit, null, null, null, ShellPathPolicy.noShell());
    }

    public HarnessSkillMiddleware(
            List<AgentSkillRepository> repositories, Toolkit toolkit, SkillFilter builderFilter) {
        this(repositories, toolkit, builderFilter, null, null, ShellPathPolicy.noShell());
    }

    public HarnessSkillMiddleware(
            List<AgentSkillRepository> repositories,
            Toolkit toolkit,
            SkillFilter builderFilter,
            SkillVisibilityFilter visibilityFilter) {
        this(
                repositories,
                toolkit,
                builderFilter,
                visibilityFilter,
                null,
                ShellPathPolicy.noShell());
    }

    /**
     * Full constructor.
     *
     * @param repositories     compose-ordered list (low-to-high priority)
     * @param toolkit          toolkit being assembled for the agent
     * @param builderFilter    skill filter passed at agent build time (may be {@code null})
     * @param visibilityFilter optional per-request filter (canary/allow-list)
     * @param stager           marketplace stager; {@code null} disables staging entirely
     * @param shellPathPolicy  policy for resolving {@code <files-root>} per shell mode; never
     *                         {@code null} — pass {@link ShellPathPolicy#noShell()} when no
     *                         shell tool is registered
     */
    public HarnessSkillMiddleware(
            List<AgentSkillRepository> repositories,
            Toolkit toolkit,
            SkillFilter builderFilter,
            SkillVisibilityFilter visibilityFilter,
            MarketplaceStager stager,
            ShellPathPolicy shellPathPolicy) {
        this(
                repositories,
                toolkit,
                builderFilter,
                visibilityFilter,
                stager,
                shellPathPolicy,
                false,
                null);
    }

    /**
     * Creates a middleware whose merged repository view is captured once during construction.
     * Filters remain per-call, and lazy resource access remains bound to the current context.
     */
    public static HarnessSkillMiddleware frozen(
            List<AgentSkillRepository> repositories,
            Toolkit toolkit,
            SkillFilter builderFilter,
            SkillVisibilityFilter visibilityFilter,
            MarketplaceStager stager,
            ShellPathPolicy shellPathPolicy) {
        return frozen(
                repositories,
                toolkit,
                builderFilter,
                visibilityFilter,
                stager,
                shellPathPolicy,
                null);
    }

    /**
     * Freezes repositories except for the workspace source that requires a runtime identity.
     * Its entries are loaded with the current caller and merged in the original priority order.
     */
    public static HarnessSkillMiddleware frozen(
            List<AgentSkillRepository> repositories,
            Toolkit toolkit,
            SkillFilter builderFilter,
            SkillVisibilityFilter visibilityFilter,
            MarketplaceStager stager,
            ShellPathPolicy shellPathPolicy,
            AgentSkillRepository scopedWorkspaceRepository) {
        return new HarnessSkillMiddleware(
                repositories,
                toolkit,
                builderFilter,
                visibilityFilter,
                stager,
                shellPathPolicy,
                true,
                scopedWorkspaceRepository);
    }

    private HarnessSkillMiddleware(
            List<AgentSkillRepository> repositories,
            Toolkit toolkit,
            SkillFilter builderFilter,
            SkillVisibilityFilter visibilityFilter,
            MarketplaceStager stager,
            ShellPathPolicy shellPathPolicy,
            boolean freezeRepositories,
            AgentSkillRepository scopedWorkspaceRepository) {
        this.repositories = repositories != null ? List.copyOf(repositories) : List.of();
        this.builderFilter = builderFilter != null ? builderFilter : SkillFilter.all();
        this.visibilityFilter = visibilityFilter;
        this.stager = stager;
        this.shellPathPolicy =
                shellPathPolicy != null ? shellPathPolicy : ShellPathPolicy.noShell();
        this.isolationScope = IsolationScope.USER;
        this.runtime = new SkillRuntime();
        this.scopedWorkspaceRepository = scopedWorkspaceRepository;
        // Pre-resolve source namespaces once at build time. The compose order is fixed for
        // the lifetime of the middleware, so this is safe and avoids repeated work per call.
        this.sourceNamespaces = MarketplaceStager.resolveSourceNamespaces(this.repositories);
        if (freezeRepositories && scopedWorkspaceRepository != null) {
            Map<AgentSkillRepository, List<AgentSkill>> snapshots = new IdentityHashMap<>();
            for (AgentSkillRepository repo : this.repositories) {
                if (repo != scopedWorkspaceRepository) {
                    snapshots.put(
                            repo, new ArrayList<>(readRepository(repo, RuntimeContext.empty())));
                }
            }
            this.frozenRepositories = Collections.unmodifiableMap(snapshots);
        } else {
            this.frozenRepositories = Map.of();
        }
        this.frozenSkills =
                freezeRepositories && scopedWorkspaceRepository == null
                        ? Collections.unmodifiableMap(
                                new LinkedHashMap<>(mergeRepositories(RuntimeContext.empty())))
                        : null;
        this.runtime.prepareToolkit(toolkit);
    }

    /** Narrow declaration: subclasses overriding more hooks must extend this set. */
    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_SYSTEM_PROMPT);
    }

    /** Visible for tests / introspection. */
    public SkillRuntime runtime() {
        return runtime;
    }

    /**
     * Overrides the isolation dimension used to separate {@code .skills-cache} subtrees.
     * Defaults to {@link IsolationScope#USER}, matching the default for runtime data.
     */
    public HarnessSkillMiddleware isolationScope(IsolationScope scope) {
        this.isolationScope = scope;
        return this;
    }

    /** Whether repository enumeration is frozen to the construction-time snapshot. */
    public boolean isFrozen() {
        return frozenSkills != null;
    }

    /**
     * Pre-stages marketplace skill resources to {@code .skills-cache/} on the host workspace.
     * Intended to be called <em>before</em> sandbox start so that workspace projection picks up
     * the staged content in the same call. Safe to call multiple times — staging is idempotent
     * (content-hash guarded). Delegates to {@link #prestageForProjection} and discards the
     * returned projection roots.
     *
     * @param ctx the per-call runtime context
     */
    public void prestageMarketplaceSkills(RuntimeContext ctx) {
        prestageForProjection(ctx);
    }

    /**
     * Pre-stages exactly like {@link #prestageMarketplaceSkills} and additionally returns this
     * call's {@code .skills-cache} projection roots: one explicit {@code
     * .skills-cache/<scope>/<ns>/<skill>} subtree per staged skill.
     *
     * <p>The returned list is authoritative for the whole cache subtree in workspace projection:
     * directories staged by earlier calls (e.g. under a since-shrunken grant) stay on disk — the
     * shared cache is swept only by the grace-window orphan GC, never deleted mid-flight — but
     * are no longer projected into this call's sandbox. An empty list means nothing of the cache
     * may project for this call.
     *
     * @param ctx the per-call runtime context
     * @return the per-call cache projection roots; {@code null} when this middleware has no
     *     stager (nothing it manages lives on disk, so projection stays configured as-is)
     */
    public List<String> prestageForProjection(RuntimeContext ctx) {
        if (stager == null) {
            return null;
        }
        if (ctx == null) {
            ctx = RuntimeContext.empty();
        }
        Map<String, RepoBound> merged = skillsForCall(ctx);
        if (merged.isEmpty()) {
            return List.of();
        }
        List<RepoBound> visible = applyVisibility(merged.values(), ctx);
        List<RepoBound> enabled =
                applyCapabilityFilter(applySkillFilter(visible, effectiveFilter(ctx)), ctx);
        if (enabled.isEmpty()) {
            return List.of();
        }
        Map<String, StageResult> staged = stager.stage(enabled, sourceNamespaces, scopeKeyFor(ctx));
        List<String> roots = new ArrayList<>(staged.size());
        for (StageResult result : staged.values()) {
            if (result instanceof StageResult.Cached cached) {
                roots.add(MarketplaceStager.projectionRoot(cached));
            }
        }
        Collections.sort(roots);
        return roots;
    }

    @Override
    public Mono<String> onSystemPrompt(Agent agent, RuntimeContext ctx, String currentPrompt) {
        if (ctx == null) {
            ctx = RuntimeContext.empty();
        }

        Toolkit agentToolkit = agent != null ? agent.getToolkit() : null;

        Map<String, RepoBound> merged = skillsForCall(ctx);
        if (merged.isEmpty()) {
            runtime.install(SkillCatalog.empty(), ctx, agentToolkit);
            registerSkillsMaterial(ctx, "");
            return Mono.just(currentPrompt);
        }

        List<RepoBound> visible = applyVisibility(merged.values(), ctx);
        List<RepoBound> enabled =
                applyCapabilityFilter(applySkillFilter(visible, effectiveFilter(ctx)), ctx);
        if (enabled.isEmpty()) {
            runtime.install(SkillCatalog.empty(), ctx, agentToolkit);
            registerSkillsMaterial(ctx, "");
            return Mono.just(currentPrompt);
        }

        Map<String, StageResult> staged =
                stager != null
                        ? stager.stage(enabled, sourceNamespaces, scopeKeyFor(ctx))
                        : Map.of();

        List<HarnessSkillEntry> entries = new ArrayList<>(enabled.size());
        for (RepoBound bound : enabled) {
            SkillResources lazy = null;
            if (bound.repo() instanceof LazyResourceCapable lrc) {
                try {
                    lazy = lrc.resourcesFor(bound.skill().getName(), ctx);
                } catch (Exception e) {
                    log.debug(
                            "resourcesFor({}) failed; continuing without lazy: {}",
                            bound.skill().getName(),
                            e.getMessage());
                }
            } else if (bound.skill().getOriginDir().isPresent()) {
                lazy = originResources(bound.skill().getOriginDir().get());
            }
            StageResult stage = staged.getOrDefault(bound.skill().getName(), StageResult.NONE);
            String filesRoot = shellPathPolicy.resolve(bound.skill().getName(), stage);
            entries.add(new HarnessSkillEntry(bound.skill(), lazy, filesRoot));
        }

        SkillCatalog catalog = SkillCatalog.of(entries);
        runtime.install(catalog, ctx, agentToolkit);

        boolean canDiscover =
                agentToolkit != null
                        && agentToolkit.getTool(SkillLoadTool.TOOL_NAME, ctx.getToolRequestConfig())
                                instanceof SkillLoadTool;
        registerSkillsMaterial(ctx, runtime.renderPrompt(catalog, SkillFilter.all(), canDiscover));
        return Mono.just(currentPrompt);
    }

    /**
     * Register the catalog as required material so skill discovery survives history compaction.
     * A blank item replaces the previous catalog when no skills are visible.
     */
    private static void registerSkillsMaterial(RuntimeContext ctx, String block) {
        WorkspaceContextMaterials.register(
                ctx,
                List.of(
                        ContextItem.runtimeState(
                                "skills",
                                HarnessContextBuilder.SKILL_CATALOG_SOURCE_ID,
                                true,
                                block)));
    }

    // ---------------------------------------------------------------------
    //  Internals
    // ---------------------------------------------------------------------

    private static SkillResources originResources(Path originDir) {
        return new SkillResources() {
            @Override
            public Optional<String> read(String relativePath) {
                return SkillFileSystemHelper.readResource(originDir, relativePath);
            }

            @Override
            public Optional<byte[]> readBinary(String relativePath) {
                return SkillFileSystemHelper.readResourceBinary(originDir, relativePath);
            }

            @Override
            public List<String> list() {
                return SkillFileSystemHelper.listResourcePaths(originDir);
            }
        };
    }

    private Map<String, RepoBound> skillsForCall(RuntimeContext ctx) {
        return frozenSkills != null ? frozenSkills : mergeRepositories(ctx);
    }

    private SkillFilter effectiveFilter(RuntimeContext ctx) {
        return builderFilter.overlay(ctx != null ? ctx.get(SkillFilter.class) : null);
    }

    /**
     * Grant-layer skill visibility. Runs after the subclass hooks so an override cannot drop
     * authorization filtering; the returned list feeds the prompt, the per-call catalog (the
     * load tool's authorization boundary) and marketplace staging.
     *
     * <p>A missing surface means this pass never entered an agent {@code call()} (whose funnel
     * always writes one): treat it as unrestricted — direct middleware use is trusted assembler
     * code, the same stance as the core execution gates.
     *
     * @param input the skills remaining after the visibility and skill filters
     * @param ctx the per-call runtime context carrying the grant set
     * @return the granted subset; the input unchanged when no surface is present
     */
    private List<RepoBound> applyCapabilityFilter(List<RepoBound> input, RuntimeContext ctx) {
        CapabilitySurface surface = ctx != null ? ctx.get(CapabilitySurface.class) : null;
        if (surface == null || input.isEmpty()) {
            return input;
        }
        return input.stream().filter(bound -> surface.allowsSkill(bound.skill())).toList();
    }

    private List<RepoBound> applySkillFilter(
            java.util.Collection<RepoBound> input, SkillFilter filter) {
        if (input.isEmpty()) {
            return List.of();
        }
        SkillFilter effective = filter != null ? filter : SkillFilter.all();
        List<RepoBound> out = new ArrayList<>(input.size());
        for (RepoBound bound : input) {
            if (effective.isAllowed(bound.skill().getName())) {
                out.add(bound);
            }
        }
        return out;
    }

    /**
     * Merge skills from every repository, in compose order. Later entries with the same
     * {@code AgentSkill.name} win. Also remembers the source repository per winning skill so
     * subsequent steps (lazy resources, marketplace stage) can act on it.
     */
    private LinkedHashMap<String, RepoBound> mergeRepositories(RuntimeContext ctx) {
        LinkedHashMap<String, RepoBound> merged = new LinkedHashMap<>(); // keyed by skill name
        CapabilitySurface surface = ctx != null ? ctx.get(CapabilitySurface.class) : null;
        for (AgentSkillRepository repo : repositories) {
            List<AgentSkill> skills = frozenRepositories.get(repo);
            if (skills == null) {
                skills = readRepository(repo, ctx);
            }
            for (AgentSkill skill : skills) {
                if (skill == null || skill.getName() == null) {
                    continue;
                }
                // A live, ungranted override must not hide a granted frozen copy with the
                // same name. The final capability filter still validates the winner.
                if (repo == scopedWorkspaceRepository
                        && surface != null
                        && !surface.allowsSkill(skill)) {
                    continue;
                }
                merged.put(skill.getName(), new RepoBound(skill, repo));
            }
        }
        return merged;
    }

    private static List<AgentSkill> readRepository(AgentSkillRepository repo, RuntimeContext ctx) {
        try {
            List<AgentSkill> skills =
                    repo instanceof RuntimeContextSkillRepository contextRepository
                            ? contextRepository.getAllSkills(ctx)
                            : repo.getAllSkills();
            return skills == null ? List.of() : skills;
        } catch (Exception e) {
            log.warn(
                    "Skill repository {} failed to load: {}",
                    repo.getClass().getSimpleName(),
                    e.getMessage());
            return List.of();
        }
    }

    private List<RepoBound> applyVisibility(
            java.util.Collection<RepoBound> input, RuntimeContext ctx) {
        if (visibilityFilter == null || input.isEmpty()) {
            return new ArrayList<>(input);
        }
        Map<AgentSkill, RepoBound> bySkill = new IdentityHashMap<>();
        List<AgentSkill> raw = new ArrayList<>(input.size());
        for (RepoBound rb : input) {
            bySkill.put(rb.skill(), rb);
            raw.add(rb.skill());
        }
        List<AgentSkill> filtered;
        try {
            filtered = visibilityFilter.filter(raw, ctx);
        } catch (Exception e) {
            log.warn(
                    "SkillVisibilityFilter {} failed; treating as pass-through: {}",
                    visibilityFilter.getClass().getSimpleName(),
                    e.getMessage());
            return new ArrayList<>(input);
        }
        if (filtered == null) {
            return new ArrayList<>(input);
        }
        List<RepoBound> out = new ArrayList<>(filtered.size());
        for (AgentSkill s : filtered) {
            RepoBound rb = bySkill.get(s);
            if (rb != null) {
                out.add(rb);
            }
        }
        return out;
    }
}
