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
package io.agentscope.harness.agent.sandbox.impl.bubblewrap;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.sandbox.AbstractBaseSandbox;
import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxFileTransfer;
import io.agentscope.harness.agent.sandbox.WorkspaceMountSupport;
import io.agentscope.harness.agent.sandbox.layout.BindMountEntry;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceEntry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Linux Bubblewrap ({@code bwrap}) local {@link io.agentscope.harness.agent.sandbox.Sandbox}
 * backend.
 *
 * <p>Runs commands inside ephemeral Linux namespaces ({@code --unshare-all}, private {@code /proc}
 * and {@code /dev}, read-write workspace and {@code /tmp} bind mounts, read-only system mounts) via
 * {@link ProcessBuilder} without requiring a container daemon or image pulls.
 */
public class BubblewrapSandbox extends AbstractBaseSandbox implements SandboxFileTransfer {

    private static final Logger log = LoggerFactory.getLogger(BubblewrapSandbox.class);

    static final String SANDBOX_TMPDIR = "/tmp";
    static final String SANDBOX_CACHE_DIR = "/tmp/.agentscope-cache";

    private static final int OUTPUT_TRUNCATE_BYTES = 512 * 1024;
    private static final int PROBE_CLI_TIMEOUT_SECONDS = 15;
    private static final int TAR_TIMEOUT_SECONDS = 120;
    private static final int FILE_IO_TIMEOUT_SECONDS = 120;
    private static final Set<String> RESERVED_MOUNT_TARGETS =
            Set.of(
                    "/",
                    "/proc",
                    "/dev",
                    "/tmp",
                    "/run",
                    "/var",
                    "/var/tmp",
                    "/usr",
                    "/etc",
                    "/bin",
                    "/sbin",
                    "/lib",
                    "/lib64");
    private static final List<String> READONLY_ETC_ENTRIES =
            List.of(
                    "/etc/resolv.conf",
                    "/etc/hosts",
                    "/etc/nsswitch.conf",
                    "/etc/passwd",
                    "/etc/group",
                    "/etc/alternatives",
                    "/etc/ssl",
                    "/etc/pki",
                    "/etc/ca-certificates");
    private static final List<String> ROOT_USR_MERGE_CANDIDATES =
            List.of("/bin", "/sbin", "/lib", "/lib64");

    private static final String EXEC_WRAPPER =
            "tmp=/tmp/agentscope-exec.$$; trap 'rm -f $tmp' EXIT; cat > $tmp; "
                    + "bytes=$(wc -c < $tmp); if [ \"$bytes\" -ne \"$1\" ]; then exit 125; fi; "
                    + "sh $tmp";

    private static final String READ_FILE_SCRIPT =
            "resolved=$(realpath -e -- \"$1\") || exit 66; "
                    + "root=\"$2\"; "
                    + "case \"$resolved\" in "
                    + "\"$root\"/*) [ -f \"$resolved\" ] || exit 66; cat -- \"$resolved\" ;; "
                    + "*) exit 65 ;; "
                    + "esac";

    private static final String WRITE_FILE_SCRIPT =
            "target_arg=\"$1\"; root=\"$2\"; "
                    + "parent=$(dirname -- \"$target_arg\") && "
                    + "mkdir -p -- \"$parent\" && "
                    + "resolved_parent=$(realpath -e -- \"$parent\") || exit 65; "
                    + "case \"$resolved_parent\" in "
                    + "\"$root\"|\"$root\"/*) ;; "
                    + "*) exit 65 ;; "
                    + "esac; "
                    + "target=\"$resolved_parent/$(basename -- \"$target_arg\")\"; "
                    + "[ ! -L \"$target\" ] || exit 65; "
                    + "cat > \"$target\" && chmod 0644 \"$target\"";

    private final BubblewrapSandboxState bwrapState;
    private final HostEnvironment hostEnv;

    // Tracks only a sandbox root directory allocated during the current start() call.
    private String createdRootDuringStart;

    public BubblewrapSandbox(BubblewrapSandboxState state) {
        this(state, HostEnvironment.SYSTEM);
    }

    BubblewrapSandbox(BubblewrapSandboxState state, HostEnvironment hostEnv) {
        super(Objects.requireNonNull(state, "state"));
        this.bwrapState = state;
        this.hostEnv = Objects.requireNonNull(hostEnv, "hostEnv");
    }

    @Override
    protected void doPrepareSandbox() throws Exception {
        createdRootDuringStart = null;
        validateHostAndBinary();
        validateWorkspaceMountPath(bwrapState.getWorkspaceRoot());
        ensureHostDirectories();
    }

    @Override
    public boolean isRunning() {
        return super.isRunning()
                && bwrapState.getHostWorkdir() != null
                && !bwrapState.getHostWorkdir().isBlank();
    }

    @Override
    protected boolean isSandboxAllocationCreatedDuringStart() {
        return createdRootDuringStart != null;
    }

    @Override
    protected String getWorkspaceRoot() {
        return bwrapState.getWorkspaceRoot();
    }

    @Override
    public void shutdown() throws Exception {
        String rootDir = bwrapState.getSandboxRootDir();
        if (rootDir == null || rootDir.isBlank()) {
            if (bwrapState.isDirectoriesOwned()) {
                clearAllocatedPaths();
            }
            return;
        }
        if (!bwrapState.isDirectoriesOwned()) {
            log.debug(
                    "[sandbox-bwrap] Skipping shutdown cleanup for caller-owned directory: {}",
                    rootDir);
            return;
        }
        deleteHostTreeNoFollow(Path.of(rootDir));
        clearAllocatedPaths();
    }

    @Override
    public void cleanupAfterStartFailure() throws Exception {
        String created = createdRootDuringStart;
        if (bwrapState.isDirectoriesOwned() && created != null) {
            deleteHostTreeNoFollow(Path.of(created));
            if (created.equals(bwrapState.getSandboxRootDir())) {
                clearAllocatedPaths();
            }
            createdRootDuringStart = null;
        }
    }

    private void clearAllocatedPaths() {
        bwrapState.setSandboxRootDir(null);
        bwrapState.setHostWorkdir(null);
        bwrapState.setHostTmpdir(null);
        markWorkspaceUnready();
    }

    private void markWorkspaceUnready() {
        bwrapState.setWorkspaceRootReady(false);
        bwrapState.setWorkspaceProjectionHash(null);
    }

    private void validateHostAndBinary() {
        if (!hostEnv.isLinux()) {
            throw new SandboxException.SandboxConfigurationException(
                    "Bubblewrap sandbox requires a Linux host (detected OS: '"
                            + hostEnv.osName()
                            + "'). Use DockerFilesystemSpec or LocalFilesystemSpec on non-Linux"
                            + " platforms.");
        }
        String binary = effectiveBinary();
        ProcessResult probe;
        try {
            probe =
                    runProcess(
                            List.of(binary, "--version"),
                            null,
                            PROBE_CLI_TIMEOUT_SECONDS,
                            64 * 1024);
        } catch (IOException e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Bubblewrap executable '"
                            + binary
                            + "' was not found or could not be executed. Install bubblewrap (for"
                            + " example 'apt install bubblewrap' or 'dnf install bubblewrap') or"
                            + " configure bwrapBinary(...).",
                    e);
        } catch (Exception e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Failed to verify Bubblewrap executable '" + binary + "': " + e.getMessage(),
                    e);
        }
        if (probe.timedOut() || probe.exitCode() != 0) {
            throw new SandboxException.SandboxConfigurationException(
                    "Bubblewrap probe '"
                            + binary
                            + " --version' failed (exit="
                            + probe.exitCode()
                            + "): "
                            + probe.stderr().strip());
        }
    }

    private void ensureHostDirectories() throws IOException {
        String existingWorkdir = bwrapState.getHostWorkdir();
        String existingTmpdir = bwrapState.getHostTmpdir();

        Path workdirPath = null;
        Path tmpdirPath = null;
        if (existingWorkdir != null
                && !existingWorkdir.isBlank()
                && existingTmpdir != null
                && !existingTmpdir.isBlank()) {
            Path candidateWork = Path.of(existingWorkdir).toAbsolutePath().normalize();
            Path candidateTmp = Path.of(existingTmpdir).toAbsolutePath().normalize();
            if (Files.exists(candidateWork, LinkOption.NOFOLLOW_LINKS)) {
                requireRealDirectory(candidateWork, "hostWorkdir");
                if (!Files.exists(candidateTmp, LinkOption.NOFOLLOW_LINKS)) {
                    createPrivateDirectory(candidateTmp);
                }
                requireRealDirectory(candidateTmp, "hostTmpdir");
                workdirPath = candidateWork.toRealPath();
                tmpdirPath = candidateTmp.toRealPath();
            }
        }

        if (workdirPath == null) {
            Path baseDir = resolveAllocationBaseDir();
            String sessionToken = sanitizeSessionToken(bwrapState.getSessionId());
            Path allocatedRoot =
                    Files.createTempDirectory(baseDir, "agentscope-bwrap-" + sessionToken + "-");
            applyOwnerOnlyDirectoryMode(allocatedRoot);
            createdRootDuringStart = allocatedRoot.toAbsolutePath().normalize().toString();

            Path newWork = allocatedRoot.resolve("workspace");
            Path newTmp = allocatedRoot.resolve("tmp");
            createPrivateDirectory(newWork);
            createPrivateDirectory(newTmp);

            workdirPath = newWork.toRealPath();
            tmpdirPath = newTmp.toRealPath();

            bwrapState.setSandboxRootDir(createdRootDuringStart);
            bwrapState.setHostWorkdir(workdirPath.toString());
            bwrapState.setHostTmpdir(tmpdirPath.toString());
            markWorkspaceUnready();
        }

        Path cachePath = null;
        if (bwrapState.getHostCacheDir() != null && !bwrapState.getHostCacheDir().isBlank()) {
            Path rawCache = Path.of(bwrapState.getHostCacheDir()).toAbsolutePath().normalize();
            if (Files.isSymbolicLink(rawCache)) {
                throw new SandboxException.SandboxConfigurationException(
                        "hostCacheDir must not be a symbolic link: " + rawCache);
            }
            if (!Files.exists(rawCache, LinkOption.NOFOLLOW_LINKS)) {
                createPrivateDirectory(rawCache);
            }
            requireRealDirectory(rawCache, "hostCacheDir");
            cachePath = rawCache.toRealPath();
            bwrapState.setHostCacheDir(cachePath.toString());
        }

        if (pathsOverlap(workdirPath, tmpdirPath)) {
            throw new SandboxException.SandboxConfigurationException(
                    "Bubblewrap hostWorkdir must not overlap hostTmpdir");
        }
        if (cachePath != null) {
            if (pathsOverlap(workdirPath, cachePath)) {
                throw new SandboxException.SandboxConfigurationException(
                        "Bubblewrap hostWorkdir must not overlap hostCacheDir");
            }
            if (pathsOverlap(tmpdirPath, cachePath)) {
                throw new SandboxException.SandboxConfigurationException(
                        "Bubblewrap hostTmpdir must not overlap hostCacheDir");
            }
        }
    }

    private Path resolveAllocationBaseDir() throws IOException {
        if (bwrapState.getHostBaseDir() != null && !bwrapState.getHostBaseDir().isBlank()) {
            Path base = Path.of(bwrapState.getHostBaseDir()).toAbsolutePath().normalize();
            if (Files.isSymbolicLink(base)) {
                throw new SandboxException.SandboxConfigurationException(
                        "hostBaseDir must not be a symbolic link: " + base);
            }
            if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS)) {
                createPrivateDirectory(base);
            }
            requireRealDirectory(base, "hostBaseDir");
            return base.toRealPath();
        }
        return Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
    }

    private static void createPrivateDirectory(Path dir) throws IOException {
        Files.createDirectories(dir);
        applyOwnerOnlyDirectoryMode(dir);
    }

    private static void applyOwnerOnlyDirectoryMode(Path dir) throws IOException {
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystems (used during cross-platform unit tests) have no mode bits.
        }
    }

    private static void requireRealDirectory(Path path, String label) {
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new SandboxException.SandboxConfigurationException(
                    "Bubblewrap " + label + " must be a real directory (not a symlink): " + path);
        }
    }

    static boolean pathsOverlap(Path left, Path right) {
        Path l = left.toAbsolutePath().normalize();
        Path r = right.toAbsolutePath().normalize();
        return l.startsWith(r) || r.startsWith(l);
    }

    static void validateWorkspaceMountPath(String workspaceRoot) {
        String normalized = normalizeAbsolutePath(workspaceRoot);
        if (normalized == null) {
            throw new SandboxException.SandboxConfigurationException(
                    "Bubblewrap workspaceRoot must be an absolute POSIX path: " + workspaceRoot);
        }
        for (String segment : normalized.substring(1).split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new SandboxException.SandboxConfigurationException(
                        "Bubblewrap workspaceRoot must be normalized without traversal segments: "
                                + workspaceRoot);
            }
        }
        if (RESERVED_MOUNT_TARGETS.contains(normalized) || normalized.startsWith("/tmp/")) {
            throw new SandboxException.SandboxConfigurationException(
                    "Bubblewrap workspaceRoot conflicts with reserved sandbox mount: "
                            + workspaceRoot);
        }
    }

    @Override
    protected ExecResult doExec(RuntimeContext runtimeContext, String command, int timeoutSeconds)
            throws Exception {
        byte[] script = command.getBytes(StandardCharsets.UTF_8);
        List<String> inner =
                List.of("sh", "-c", EXEC_WRAPPER, "sh", Integer.toString(script.length));
        List<String> argv = buildBwrapCommand(inner, bwrapState.getWorkspaceRoot());

        ProcessResult proc = runProcess(argv, script, timeoutSeconds, OUTPUT_TRUNCATE_BYTES);
        if (proc.timedOut()) {
            throw new SandboxException.ExecTimeoutException(command, timeoutSeconds);
        }
        ExecResult result =
                new ExecResult(proc.exitCode(), proc.stdout(), proc.stderr(), proc.truncated());
        if (!result.ok()) {
            throw new SandboxException.ExecException(result);
        }
        return result;
    }

    @Override
    protected InputStream doPersistWorkspace() throws Exception {
        List<String> tarCmd = new ArrayList<>();
        tarCmd.add("tar");
        tarCmd.addAll(
                WorkspaceMountSupport.tarExcludeArgsForBindMounts(getState().getWorkspaceSpec()));
        tarCmd.add("-cf");
        tarCmd.add("-");
        tarCmd.add("-C");
        tarCmd.add(bwrapState.getWorkspaceRoot());
        tarCmd.add(".");

        List<String> argv = buildBwrapCommand(tarCmd, bwrapState.getWorkspaceRoot());
        RawProcessResult proc = runRawProcess(argv, null, TAR_TIMEOUT_SECONDS);
        if (proc.timedOut()) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_ARCHIVE_WRITE_ERROR,
                    "bwrap tar persist timed out for session: " + bwrapState.getSessionId());
        }
        if (proc.exitCode() != 0) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_ARCHIVE_WRITE_ERROR,
                    "bwrap tar persist failed (exit=" + proc.exitCode() + "): " + proc.stderr());
        }
        return new ByteArrayInputStream(proc.stdout());
    }

    @Override
    protected void doHydrateWorkspace(InputStream archive) throws Exception {
        doSetupWorkspace();
        byte[] tarBytes = archive.readAllBytes();
        List<String> tarCmd = List.of("tar", "-xpf", "-", "-C", bwrapState.getWorkspaceRoot());
        List<String> argv = buildBwrapCommand(tarCmd, bwrapState.getWorkspaceRoot());
        RawProcessResult proc = runRawProcess(argv, tarBytes, TAR_TIMEOUT_SECONDS);
        if (proc.timedOut()) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_ARCHIVE_READ_ERROR,
                    "bwrap tar extract timed out for session: " + bwrapState.getSessionId());
        }
        if (proc.exitCode() != 0) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_ARCHIVE_READ_ERROR,
                    "bwrap tar extract failed (exit=" + proc.exitCode() + "): " + proc.stderr());
        }
    }

    @Override
    protected void doSetupWorkspace() throws Exception {
        validateMountSourcesBeforeExec();
        List<String> argv =
                buildBwrapCommand(
                        List.of("mkdir", "-p", bwrapState.getWorkspaceRoot()),
                        bwrapState.getWorkspaceRoot());
        ProcessResult result = runProcess(argv, null, PROBE_CLI_TIMEOUT_SECONDS, 64 * 1024);
        if (result.timedOut() || result.exitCode() != 0) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_START_ERROR,
                    "Failed to initialize Bubblewrap workspace (exit="
                            + result.exitCode()
                            + "): "
                            + result.stderr());
        }
    }

    @Override
    protected void doDestroyWorkspace() throws Exception {
        shutdown();
    }

    @Override
    public boolean supportsFileTransfer(String path) {
        try {
            requireTransferPath(path);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @Override
    public void uploadFile(String path, byte[] content) throws Exception {
        if (content == null) {
            throw new IllegalArgumentException("File content must not be null");
        }
        String sandboxPath = requireTransferPath(path);
        String root = normalizeAbsolutePath(bwrapState.getWorkspaceRoot());
        List<String> inner = List.of("sh", "-c", WRITE_FILE_SCRIPT, "sh", sandboxPath, root);
        List<String> argv = buildBwrapCommand(inner, root);
        RawProcessResult proc = runRawProcess(argv, content, FILE_IO_TIMEOUT_SECONDS);
        if (proc.timedOut()) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.EXEC_TIMEOUT, "Bubblewrap uploadFile timed out: " + path);
        }
        if (proc.exitCode() == 65) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.INVALID_MANIFEST_PATH,
                    "Target path escapes Bubblewrap workspace or targets a symlink: " + path);
        }
        if (proc.exitCode() != 0) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.EXEC_NONZERO,
                    "Bubblewrap uploadFile failed (exit="
                            + proc.exitCode()
                            + "): "
                            + proc.stderr());
        }
    }

    @Override
    public byte[] downloadFile(String path) throws Exception {
        String sandboxPath = requireTransferPath(path);
        String root = normalizeAbsolutePath(bwrapState.getWorkspaceRoot());
        List<String> inner = List.of("sh", "-c", READ_FILE_SCRIPT, "sh", sandboxPath, root);
        List<String> argv = buildBwrapCommand(inner, root);
        RawProcessResult proc = runRawProcess(argv, null, FILE_IO_TIMEOUT_SECONDS);
        if (proc.timedOut()) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.EXEC_TIMEOUT, "Bubblewrap downloadFile timed out: " + path);
        }
        if (proc.exitCode() == 66) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.EXEC_NONZERO, "File not found in Bubblewrap sandbox: " + path);
        }
        if (proc.exitCode() == 65) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.INVALID_MANIFEST_PATH,
                    "Target path escapes Bubblewrap workspace: " + path);
        }
        if (proc.exitCode() != 0) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.EXEC_NONZERO,
                    "Bubblewrap downloadFile failed (exit="
                            + proc.exitCode()
                            + "): "
                            + proc.stderr());
        }
        return proc.stdout();
    }

    /**
     * Build the full {@code bwrap} argument vector for a single sandboxed command invocation.
     */
    List<String> buildBwrapCommand(List<String> innerCommand, String cwd) {
        validateMountSourcesBeforeExec();
        String workspaceRoot = normalizeAbsolutePath(bwrapState.getWorkspaceRoot());
        String sandboxCwd =
                (cwd != null && !cwd.isBlank()) ? cwd : Objects.requireNonNull(workspaceRoot);

        List<String> args = new ArrayList<>();
        args.add(effectiveBinary());
        args.add("--die-with-parent");
        args.add("--new-session");
        args.add("--unshare-all");
        args.add("--proc");
        args.add("/proc");
        args.add("--dev");
        args.add("/dev");
        args.add("--bind");
        args.add(bwrapState.getHostWorkdir());
        args.add(workspaceRoot);
        args.add("--bind");
        args.add(bwrapState.getHostTmpdir());
        args.add(SANDBOX_TMPDIR);
        args.add("--tmpfs");
        args.add("/run");
        args.add("--dir");
        args.add("/var");
        args.add("--tmpfs");
        args.add("/var/tmp");

        if (bwrapState.getHostCacheDir() != null && !bwrapState.getHostCacheDir().isBlank()) {
            args.add("--bind");
            args.add(bwrapState.getHostCacheDir());
            args.add(SANDBOX_CACHE_DIR);
        }

        if (bwrapState.isAllowNetwork()) {
            args.add("--share-net");
        }

        appendReadonlySystemMounts(args);
        appendSpecBindMounts(args, workspaceRoot);

        if (bwrapState.getAdditionalArgs() != null) {
            for (String extra : bwrapState.getAdditionalArgs()) {
                if (extra != null && !extra.isBlank()) {
                    args.add(extra);
                }
            }
        }

        Map<String, String> env = buildSandboxEnvironment(workspaceRoot, sandboxCwd);
        args.add("--clearenv");
        for (Map.Entry<String, String> entry : env.entrySet()) {
            args.add("--setenv");
            args.add(entry.getKey());
            args.add(entry.getValue());
        }

        args.add("--chdir");
        args.add(sandboxCwd);
        args.add("--");
        args.addAll(innerCommand);
        return List.copyOf(args);
    }

    private void appendReadonlySystemMounts(List<String> args) {
        if (hostEnv.pathExists("/usr")) {
            args.add("--ro-bind");
            args.add("/usr");
            args.add("/usr");
        }
        args.add("--dir");
        args.add("/etc");
        for (String etcPath : READONLY_ETC_ENTRIES) {
            if (hostEnv.pathExists(etcPath)) {
                args.add("--ro-bind");
                args.add(etcPath);
                args.add(etcPath);
            }
        }
        for (String candidate : ROOT_USR_MERGE_CANDIDATES) {
            if (!hostEnv.pathExists(candidate)) {
                continue;
            }
            if (hostEnv.isSymbolicLink(candidate)) {
                args.add("--symlink");
                args.add(hostEnv.readSymbolicLink(candidate));
                args.add(candidate);
            } else {
                args.add("--ro-bind");
                args.add(candidate);
                args.add(candidate);
            }
        }
    }

    private void appendSpecBindMounts(List<String> args, String workspaceRoot) {
        if (getState().getWorkspaceSpec() == null) {
            return;
        }
        for (Map.Entry<String, WorkspaceEntry> entry :
                getState().getWorkspaceSpec().getEntries().entrySet()) {
            if (entry.getValue() instanceof BindMountEntry bm) {
                String host = WorkspaceMountSupport.normalizedHostPath(bm.getHostPath());
                if (host.isEmpty()) {
                    log.warn(
                            "[sandbox-bwrap] Skipping bind mount at key {}: blank hostPath",
                            entry.getKey());
                    continue;
                }
                String target =
                        WorkspaceMountSupport.containerMountPath(workspaceRoot, entry.getKey());
                args.add(bm.isReadOnly() ? "--ro-bind" : "--bind");
                args.add(host);
                args.add(target);
            }
        }
    }

    private Map<String, String> buildSandboxEnvironment(String workspaceRoot, String sandboxCwd) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HOME", workspaceRoot);
        env.put("TMPDIR", SANDBOX_TMPDIR);
        env.put("XDG_CACHE_HOME", SANDBOX_CACHE_DIR + "/xdg");
        env.put("PIP_CACHE_DIR", SANDBOX_CACHE_DIR + "/pip");
        env.put("UV_CACHE_DIR", SANDBOX_CACHE_DIR + "/uv");
        env.put(
                "PATH",
                workspaceRoot
                        + "/.agentscope/.venv/bin:"
                        + workspaceRoot
                        + "/.agentscope/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");

        if (getState().getWorkspaceSpec() != null
                && getState().getWorkspaceSpec().getEnvironment() != null) {
            for (Map.Entry<String, String> e :
                    getState().getWorkspaceSpec().getEnvironment().entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    env.put(e.getKey(), e.getValue());
                }
            }
        }
        if (bwrapState.getEnvironment() != null) {
            for (Map.Entry<String, String> e : bwrapState.getEnvironment().entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    env.put(e.getKey(), e.getValue());
                }
            }
        }
        env.put("PWD", sandboxCwd);
        return env;
    }

    private void validateMountSourcesBeforeExec() {
        if (bwrapState.getHostWorkdir() == null || bwrapState.getHostTmpdir() == null) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_START_ERROR,
                    "Bubblewrap host mount directories are not initialized");
        }
        requireRealDirectory(Path.of(bwrapState.getHostWorkdir()), "hostWorkdir");
        requireRealDirectory(Path.of(bwrapState.getHostTmpdir()), "hostTmpdir");
        if (bwrapState.getHostCacheDir() != null && !bwrapState.getHostCacheDir().isBlank()) {
            requireRealDirectory(Path.of(bwrapState.getHostCacheDir()), "hostCacheDir");
        }
    }

    ProcessResult runProcess(
            List<String> argv, byte[] stdinBytes, int timeoutSeconds, int maxCaptureBytes)
            throws Exception {
        Process process = new ProcessBuilder(argv).start();
        int threads = stdinBytes != null ? 3 : 2;
        ExecutorService drainer =
                Executors.newFixedThreadPool(
                        threads,
                        r -> {
                            Thread t =
                                    new Thread(
                                            r, "sandbox-bwrap-drain-" + bwrapState.getSessionId());
                            t.setDaemon(true);
                            return t;
                        });
        Future<CapturedOutput> stdoutFuture =
                drainer.submit(() -> readCapturedStream(process.getInputStream(), maxCaptureBytes));
        Future<CapturedOutput> stderrFuture =
                drainer.submit(() -> readCapturedStream(process.getErrorStream(), maxCaptureBytes));
        if (stdinBytes != null) {
            drainer.submit(
                    () -> {
                        try (OutputStream stdin = process.getOutputStream()) {
                            stdin.write(stdinBytes);
                        } catch (IOException e) {
                            log.debug(
                                    "[sandbox-bwrap] stdin write closed early: {}", e.getMessage());
                        }
                        return null;
                    });
        } else {
            process.getOutputStream().close();
        }
        drainer.shutdown();

        boolean exited = false;
        try {
            exited = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!exited) {
                terminateProcessTree(process);
                return new ProcessResult(-1, "", "timed out", false, true);
            }
            CapturedOutput stdout = stdoutFuture.get(10, TimeUnit.SECONDS);
            CapturedOutput stderr = stderrFuture.get(10, TimeUnit.SECONDS);
            return new ProcessResult(
                    process.exitValue(),
                    stdout.content(),
                    stderr.content(),
                    stdout.truncated() || stderr.truncated(),
                    false);
        } catch (InterruptedException e) {
            terminateProcessTree(process);
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            if (!exited) {
                terminateProcessTree(process);
            }
            drainer.shutdownNow();
        }
    }

    RawProcessResult runRawProcess(List<String> argv, byte[] stdinBytes, int timeoutSeconds)
            throws Exception {
        Process process = new ProcessBuilder(argv).start();
        int threads = stdinBytes != null ? 3 : 2;
        ExecutorService ioPool =
                Executors.newFixedThreadPool(
                        threads,
                        r -> {
                            Thread t =
                                    new Thread(r, "sandbox-bwrap-io-" + bwrapState.getSessionId());
                            t.setDaemon(true);
                            return t;
                        });
        Future<byte[]> stdoutFuture =
                ioPool.submit(
                        () -> {
                            ByteArrayOutputStream out = new ByteArrayOutputStream();
                            process.getInputStream().transferTo(out);
                            return out.toByteArray();
                        });
        Future<String> stderrFuture =
                ioPool.submit(
                        () ->
                                readCapturedStream(process.getErrorStream(), OUTPUT_TRUNCATE_BYTES)
                                        .content());
        if (stdinBytes != null) {
            ioPool.submit(
                    () -> {
                        try (OutputStream stdin = process.getOutputStream()) {
                            stdin.write(stdinBytes);
                        } catch (IOException e) {
                            log.debug(
                                    "[sandbox-bwrap] stdin pipe closed early: {}", e.getMessage());
                        }
                        return null;
                    });
        } else {
            process.getOutputStream().close();
        }
        ioPool.shutdown();

        boolean exited = false;
        try {
            exited = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!exited) {
                terminateProcessTree(process);
                return new RawProcessResult(-1, new byte[0], "timed out", true);
            }
            byte[] stdout = stdoutFuture.get(timeoutSeconds, TimeUnit.SECONDS);
            String stderr = stderrFuture.get(10, TimeUnit.SECONDS);
            return new RawProcessResult(process.exitValue(), stdout, stderr, false);
        } catch (InterruptedException e) {
            terminateProcessTree(process);
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            if (!exited) {
                terminateProcessTree(process);
            }
            ioPool.shutdownNow();
        }
    }

    static void terminateProcessTree(Process process) {
        if (process == null) {
            return;
        }
        try {
            ProcessHandle root = process.toHandle();
            List<ProcessHandle> descendants =
                    root.descendants()
                            .sorted(Comparator.comparingLong(ProcessHandle::pid).reversed())
                            .toList();
            for (ProcessHandle child : descendants) {
                child.destroy();
            }
            root.destroy();
            if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                for (ProcessHandle child : descendants) {
                    child.destroyForcibly();
                }
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            process.destroyForcibly();
        }
    }

    private String requireTransferPath(String path) {
        if (bwrapState.getHostWorkdir() == null || bwrapState.getHostWorkdir().isBlank()) {
            throw new IllegalArgumentException("Bubblewrap sandbox workspace is unavailable");
        }
        String resolved = resolveSandboxPath(path);
        String root = normalizeAbsolutePath(bwrapState.getWorkspaceRoot());
        if (root == null || resolved.equals(root) || !resolved.startsWith(root + "/")) {
            throw new IllegalArgumentException("Path is outside the sandbox workspace: " + path);
        }
        return resolved;
    }

    private String resolveSandboxPath(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("Path must identify a file");
        }
        String normalized = path.replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        String[] parts = normalized.split("/", -1);
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (((i > 0 || !normalized.startsWith("/")) && part.isEmpty())
                    || ".".equals(part)
                    || "..".equals(part)) {
                throw new IllegalArgumentException("Path contains traversal segments: " + path);
            }
        }
        if (normalized.startsWith("/")) {
            return normalizeAbsolutePath(normalized);
        }
        String root = normalizeAbsolutePath(bwrapState.getWorkspaceRoot());
        if (root == null) {
            throw new IllegalArgumentException("Sandbox workspace root is unavailable");
        }
        return root + "/" + normalized;
    }

    private static String normalizeAbsolutePath(String path) {
        if (path == null || path.isBlank() || !path.startsWith("/")) {
            return null;
        }
        String normalized = path.replace('\\', '/');
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private String effectiveBinary() {
        String bin = bwrapState.getBwrapBinary();
        return (bin == null || bin.isBlank()) ? "bwrap" : bin.strip();
    }

    private static String sanitizeSessionToken(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "unknown";
        }
        String clean = sessionId.replaceAll("[^a-zA-Z0-9_-]", "");
        return clean.isEmpty() ? "session" : clean.substring(0, Math.min(clean.length(), 24));
    }

    private static void deleteHostTreeNoFollow(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(root)) {
            Files.deleteIfExists(root);
            return;
        }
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
                        if (exc != null) {
                            throw exc;
                        }
                        Files.deleteIfExists(dir);
                        return FileVisitResult.CONTINUE;
                    }
                });
    }

    private static CapturedOutput readCapturedStream(InputStream in, int maxBytes)
            throws IOException {
        byte[] buf = new byte[Math.min(maxBytes, 64 * 1024)];
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        int total = 0;
        boolean truncated = false;
        int read;
        while ((read = in.read(buf)) != -1) {
            if (total < maxBytes) {
                int toCopy = Math.min(read, maxBytes - total);
                captured.write(buf, 0, toCopy);
                total += toCopy;
                if (toCopy < read) {
                    truncated = true;
                }
            } else if (read > 0) {
                truncated = true;
            }
        }
        return new CapturedOutput(captured.toString(StandardCharsets.UTF_8), truncated);
    }

    private record CapturedOutput(String content, boolean truncated) {}

    record ProcessResult(
            int exitCode, String stdout, String stderr, boolean truncated, boolean timedOut) {}

    record RawProcessResult(int exitCode, byte[] stdout, String stderr, boolean timedOut) {}

    interface HostEnvironment {
        HostEnvironment SYSTEM =
                new HostEnvironment() {
                    @Override
                    public String osName() {
                        return System.getProperty("os.name", "");
                    }

                    @Override
                    public boolean pathExists(String path) {
                        return Files.exists(Path.of(path), LinkOption.NOFOLLOW_LINKS);
                    }

                    @Override
                    public boolean isSymbolicLink(String path) {
                        return Files.isSymbolicLink(Path.of(path));
                    }

                    @Override
                    public String readSymbolicLink(String path) {
                        try {
                            return Files.readSymbolicLink(Path.of(path)).toString();
                        } catch (IOException e) {
                            throw new SandboxException.SandboxConfigurationException(
                                    "Failed to read host symlink " + path, e);
                        }
                    }
                };

        String osName();

        default boolean isLinux() {
            return osName().toLowerCase(Locale.ROOT).contains("linux");
        }

        boolean pathExists(String path);

        boolean isSymbolicLink(String path);

        String readSymbolicLink(String path);
    }
}
