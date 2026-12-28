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
package io.agentscope.extensions.sandbox.kubernetes;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.extensions.sandbox.kubernetes.client.Sandbox;
import io.agentscope.extensions.sandbox.kubernetes.client.SandboxClient;
import io.agentscope.extensions.sandbox.kubernetes.client.exceptions.SandboxCreationException;
import io.agentscope.extensions.sandbox.kubernetes.client.exceptions.SandboxRequestException;
import io.agentscope.extensions.sandbox.kubernetes.client.model.ExecutionResult;
import io.agentscope.harness.agent.sandbox.AbstractBaseSandbox;
import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxFileTransfer;
import io.agentscope.harness.agent.sandbox.WorkspaceMountSupport;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Harness {@link io.agentscope.harness.agent.sandbox.Sandbox} backed by an
 * agent-sandbox CRD via the Java client SDK.
 *
 * <p>Assumes the runtime image conforms to the AgentScope runtime contract (see the sandbox
 * documentation): {@code POST /execute} interprets the command with a POSIX shell, and the
 * file API ({@code /upload} / {@code /download}) is rooted at a known base directory.
 *
 * <p>Workspace archives (persist / hydrate) are transferred through the runtime file API
 * ({@code files().read()} / {@code files().write()}) when {@code fileApiBaseDir} is
 * configured; when it is blank, transfers fall back to base64 payloads over {@code exec}.
 * Single-file transfers requested by the harness filesystem ({@link SandboxFileTransfer})
 * also go through the file API for paths under {@code fileApiBaseDir}.
 */
public class KubernetesSandbox extends AbstractBaseSandbox implements SandboxFileTransfer {

    private static final Logger log = LoggerFactory.getLogger(KubernetesSandbox.class);

    /** Relative directory (under the runtime file API base dir) for temp archives. */
    private static final String TMP_DIR_REL = ".agentscope-tmp";

    private final KubernetesSandboxState k8sState;
    private final SandboxClient sdkClient;
    private Sandbox sdkSandbox;
    private String claimCreatedDuringStart;
    private boolean prepareAttempted;
    private SandboxCreationException initialCreationFailure;

    public KubernetesSandbox(KubernetesSandboxState state, Sandbox sdkSandbox) {
        this(state, null, sdkSandbox, false);
    }

    KubernetesSandbox(
            KubernetesSandboxState state,
            SandboxClient sdkClient,
            Sandbox sdkSandbox,
            boolean claimCreatedForInitialStart) {
        super(state);
        this.k8sState = state;
        this.sdkClient = sdkClient;
        this.sdkSandbox = sdkSandbox;
        this.claimCreatedDuringStart = claimCreatedForInitialStart ? state.getClaimName() : null;
    }

    KubernetesSandbox(
            KubernetesSandboxState state,
            SandboxClient sdkClient,
            SandboxCreationException creationFailure) {
        this(state, sdkClient, creationFailure.getSandbox(), true);
        this.initialCreationFailure = creationFailure;
    }

    void deferCreationFailure(Exception failure) {
        initialCreationFailure = new SandboxCreationException(sdkSandbox, failure);
    }

    @Override
    protected void doPrepareSandbox() throws Exception {
        if (prepareAttempted) {
            claimCreatedDuringStart = null;
        }
        prepareAttempted = true;
        if (initialCreationFailure != null) {
            SandboxCreationException failure = initialCreationFailure;
            initialCreationFailure = null;
            throw failure;
        }
        if (sdkClient != null && !sdkSandbox.isActive()) {
            sdkSandbox = sdkClient.getSandbox(k8sState.getClaimName(), k8sState.getNamespace());
            refreshSandboxCoordinates();
        }
    }

    void refreshSandboxCoordinates() {
        k8sState.setSandboxName(sdkSandbox.sandboxId());
        k8sState.setPodIP(sdkSandbox.getPodIp());
        try {
            k8sState.setPodName(sdkSandbox.getPodName());
        } catch (Exception e) {
            log.debug("[sandbox-k8s] Could not resolve pod name: {}", e.getMessage());
        }
    }

    @Override
    public void stop() throws Exception {
        try {
            super.stop();
        } catch (Exception e) {
            try {
                sdkSandbox.closeConnection();
            } catch (Exception closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    @Override
    public boolean isRunning() {
        return super.isRunning() && sdkSandbox.isActive();
    }

    /** Closes this call's local transport while preserving the retained remote claim. */
    @Override
    public void onRetained() {
        sdkSandbox.closeConnection();
    }

    /** Deletes only a claim returned by the create call associated with the first start. */
    @Override
    public void cleanupAfterStartFailure() throws Exception {
        sdkSandbox.closeConnection();
        String createdClaim = claimCreatedDuringStart;
        if (k8sState.isClaimOwned() && createdClaim != null) {
            terminateClaim(createdClaim);
            clearDeletedClaim(createdClaim);
        }
    }

    @Override
    public void shutdown() throws Exception {
        sdkSandbox.closeConnection();
        if (!k8sState.isClaimOwned()) {
            log.debug(
                    "[sandbox-k8s] Claim {} not owned, closing connection only",
                    k8sState.getClaimName());
            return;
        }
        String claimName = k8sState.getClaimName();
        // Public handles may carry their allocation identity only in the SDK.
        if (claimName == null || claimName.isBlank()) {
            claimName = sdkSandbox.claimName();
        }
        if (claimName == null || claimName.isBlank()) {
            return;
        }
        terminateClaim(claimName);
        clearDeletedClaim(claimName);
    }

    private void terminateClaim(String claimName) {
        sdkSandbox.terminate();
        log.debug("[sandbox-k8s] Terminated claim {} in {}", claimName, k8sState.getNamespace());
    }

    private void clearDeletedClaim(String claimName) {
        String recordedClaim = k8sState.getClaimName();
        if (recordedClaim == null || recordedClaim.isBlank() || claimName.equals(recordedClaim)) {
            k8sState.setClaimName(null);
            k8sState.setSandboxName(null);
            k8sState.setPodName(null);
            k8sState.setPodIP(null);
            markWorkspaceUnready();
        }
        if (claimName.equals(claimCreatedDuringStart)) {
            claimCreatedDuringStart = null;
        }
    }

    private void markWorkspaceUnready() {
        k8sState.setWorkspaceRootReady(false);
        k8sState.setWorkspaceProjectionHash(null);
    }

    @Override
    protected ExecResult doExec(RuntimeContext runtimeContext, String command, int timeoutSeconds)
            throws Exception {
        requireActiveConnection();
        if (command == null || command.isBlank()) {
            throw new SandboxException.ExecException(
                    2, "", "empty command rejected by KubernetesSandbox");
        }
        String wrapped =
                "cd " + shellQuote(k8sState.getWorkspaceRoot()) + " && (\n" + command + "\n)";
        ExecutionResult result;
        try {
            result =
                    sdkSandbox
                            .commands()
                            .run(wrapped, Duration.ofSeconds(Math.max(timeoutSeconds, 1)));
        } catch (SandboxRequestException e) {
            if (e.isExecutionOutcomeUnknown()) {
                throw new SandboxException.ExecStatusUnknownException(e.getMessage(), e);
            }
            throw e;
        }

        boolean truncated = false;
        String stdout = result.getStdout() != null ? result.getStdout() : "";
        String stderr = result.getStderr() != null ? result.getStderr() : "";

        ExecResult execResult = new ExecResult(result.getExitCode(), stdout, stderr, truncated);
        if (result.isTimedOut() || !execResult.ok()) {
            throw new SandboxException.ExecException(
                    result.getExitCode(), stdout, stderr, result.isTimedOut());
        }
        return execResult;
    }

    @Override
    protected InputStream doPersistWorkspace() throws Exception {
        requireActiveConnection();
        String root = k8sState.getWorkspaceRoot();
        StringBuilder tarArgs = new StringBuilder();
        // The temp archive may live inside the workspace when the file API is rooted there;
        // never let the archive include itself.
        tarArgs.append("--exclude=./").append(TMP_DIR_REL).append(' ');
        for (String ex :
                WorkspaceMountSupport.tarExcludeArgsForBindMounts(k8sState.getWorkspaceSpec())) {
            tarArgs.append(ex).append(' ');
        }

        if (fileApiEnabled()) {
            return persistViaFileApi(root, tarArgs.toString());
        }
        return persistViaExec(root, tarArgs.toString());
    }

    private InputStream persistViaFileApi(String root, String tarArgs) throws Exception {
        String tmpRel = TMP_DIR_REL + "/" + tempArchiveName("ws-persist") + ".tar";
        String tmpAbs = fileApiPath(tmpRel);
        String tarCmd =
                "mkdir -p "
                        + shellQuote(fileApiPath(TMP_DIR_REL))
                        + " && tar "
                        + tarArgs
                        + "-cf "
                        + shellQuote(tmpAbs)
                        + " -C "
                        + shellQuote(root)
                        + " .";
        ExecutionResult result = sdkSandbox.commands().run(tarCmd);
        if (result.getExitCode() != 0) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_ARCHIVE_WRITE_ERROR,
                    "tar failed (exit=" + result.getExitCode() + "): " + result.getStderr());
        }
        try {
            byte[] tarBytes = sdkSandbox.files().read(tmpRel);
            return new ByteArrayInputStream(tarBytes);
        } finally {
            cleanupTempFile(tmpAbs);
        }
    }

    private InputStream persistViaExec(String root, String tarArgs) throws Exception {
        String b64Script = "tar " + tarArgs + "-cf - -C " + shellQuote(root) + " . | base64";
        ExecutionResult result = sdkSandbox.commands().run(b64Script);
        if (result.getExitCode() != 0) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_ARCHIVE_WRITE_ERROR,
                    "tar+base64 failed (exit=" + result.getExitCode() + "): " + result.getStderr());
        }
        // MIME decoder tolerates line-wrapped output from GNU `base64`.
        byte[] tarBytes = java.util.Base64.getMimeDecoder().decode(result.getStdout().trim());
        return new ByteArrayInputStream(tarBytes);
    }

    @Override
    protected void doHydrateWorkspace(InputStream archive) throws Exception {
        requireActiveConnection();
        String root = k8sState.getWorkspaceRoot();
        createWorkspaceDirectory(root);

        byte[] tarBytes = archive.readAllBytes();
        if (fileApiEnabled()) {
            hydrateViaFileApi(root, tarBytes);
        } else {
            hydrateViaExec(root, tarBytes);
        }
    }

    private void hydrateViaFileApi(String root, byte[] tarBytes) throws Exception {
        String tmpRel = TMP_DIR_REL + "/" + tempArchiveName("ws-hydrate") + ".tar";
        String tmpAbs = fileApiPath(tmpRel);
        sdkSandbox.files().write(tmpRel, tarBytes);
        try {
            extractArchive(tmpAbs, root);
        } finally {
            cleanupTempFile(tmpAbs);
        }
    }

    private void hydrateViaExec(String root, byte[] tarBytes) throws Exception {
        String b64 = java.util.Base64.getEncoder().encodeToString(tarBytes);
        String tmpTar = "/tmp/" + tempArchiveName("ws-hydrate") + ".tar";

        String writeCmd = "echo '" + b64 + "' | base64 -d > " + tmpTar;
        ExecutionResult writeResult = sdkSandbox.commands().run(writeCmd);
        if (writeResult.getExitCode() != 0) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_ARCHIVE_READ_ERROR,
                    "Failed to write archive to sandbox: " + writeResult.getStderr());
        }
        try {
            extractArchive(tmpTar, root);
        } finally {
            cleanupTempFile(tmpTar);
        }
    }

    /**
     * Extracts a tar archive into {@code root}, serialized per container-local lock file under
     * {@code /tmp} when {@code flock} is available. Putting the lock on {@code /tmp} avoids
     * shared RWX PVC/NFS locking quirks and lets the kernel release it automatically if the
     * process exits or is killed on timeout. Continues PR #2762 so concurrent {@code
     * hydrateWorkspace} calls cannot race inside GNU {@code tar -xpf} ({@code Cannot open: File
     * exists}).
     */
    private void extractArchive(String tarPath, String root) throws Exception {
        String tarCmd = "tar -xpf " + shellQuote(tarPath) + " -C " + shellQuote(root);
        String lockPath = "/tmp/.agentscope-hydrate-" + lockPathHash(root) + ".lock";
        String extractCmd =
                "if command -v flock >/dev/null 2>&1; then { flock 9 && "
                        + tarCmd
                        + "; } 9>>"
                        + shellQuote(lockPath)
                        + "; else "
                        + tarCmd
                        + "; fi";
        ExecutionResult extractResult = sdkSandbox.commands().run(extractCmd);
        if (extractResult.getExitCode() != 0) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_ARCHIVE_READ_ERROR,
                    "tar extract failed (exit="
                            + extractResult.getExitCode()
                            + "): "
                            + extractResult.getStderr());
        }
    }

    private static String lockPathHash(String root) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(root.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private void cleanupTempFile(String path) {
        try {
            sdkSandbox.commands().run("rm -f " + shellQuote(path));
        } catch (Exception ignored) {
            log.debug("[sandbox-k8s] Failed to clean up temp archive {}", path);
        }
    }

    @Override
    protected void doSetupWorkspace() throws Exception {
        createWorkspaceDirectory(k8sState.getWorkspaceRoot());
    }

    @Override
    protected void doDestroyWorkspace() throws Exception {
        try {
            sdkSandbox.commands().run("rm -rf " + shellQuote(k8sState.getWorkspaceRoot()));
        } catch (Exception e) {
            log.warn(
                    "[sandbox-k8s] rm -rf {} failed: {}",
                    k8sState.getWorkspaceRoot(),
                    e.getMessage());
        }
    }

    @Override
    protected String getWorkspaceRoot() {
        return k8sState.getWorkspaceRoot();
    }

    @Override
    protected boolean isSandboxAllocationCreatedDuringStart() {
        return claimCreatedDuringStart != null;
    }

    /**
     * Returns the underlying SDK sandbox handle.
     *
     * @return SDK sandbox
     */
    public Sandbox getSdkSandbox() {
        return sdkSandbox;
    }

    @Override
    public boolean supportsFileTransfer(String absolutePath) {
        return toFileApiRelative(absolutePath) != null;
    }

    @Override
    public void uploadFile(String absolutePath, byte[] content) throws Exception {
        requireActiveConnection();
        String rel = requireFileApiRelative(absolutePath);
        int slash = absolutePath.lastIndexOf('/');
        if (slash > 0) {
            // The runtime file API is not required to create parent directories.
            ExecutionResult mkdir =
                    sdkSandbox
                            .commands()
                            .run("mkdir -p " + shellQuote(absolutePath.substring(0, slash)));
            if (mkdir.getExitCode() != 0) {
                throw new SandboxException.SandboxRuntimeException(
                        SandboxErrorCode.WORKSPACE_START_ERROR,
                        "mkdir failed (exit="
                                + mkdir.getExitCode()
                                + ") for "
                                + absolutePath
                                + ": "
                                + mkdir.getStderr());
            }
        }
        sdkSandbox.files().write(rel, content);
    }

    @Override
    public byte[] downloadFile(String absolutePath) throws Exception {
        requireActiveConnection();
        return sdkSandbox.files().read(requireFileApiRelative(absolutePath));
    }

    private void createWorkspaceDirectory(String directory) {
        ExecutionResult result = sdkSandbox.commands().run("mkdir -p " + shellQuote(directory));
        if (result.getExitCode() != 0) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_START_ERROR,
                    "mkdir failed (exit="
                            + result.getExitCode()
                            + ") for "
                            + directory
                            + ": "
                            + result.getStderr());
        }
    }

    private void requireActiveConnection() {
        if (!sdkSandbox.isActive()) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.SANDBOX_CONNECTION_CLOSED,
                    "Kubernetes sandbox connection has been closed");
        }
    }

    /**
     * Maps an absolute sandbox path to a file-API-relative path, or null when the file API
     * is disabled, the path lies outside the file API base dir, or it contains traversal
     * segments (those paths are handled by the exec transfer strategy instead).
     */
    private String toFileApiRelative(String absolutePath) {
        if (!fileApiEnabled() || absolutePath == null) {
            return null;
        }
        String base = k8sState.getFileApiBaseDir();
        String normBase = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        if (!absolutePath.startsWith(normBase + "/")) {
            return null;
        }
        String rel = absolutePath.substring(normBase.length() + 1);
        if (rel.isEmpty()) {
            return null;
        }
        for (String part : rel.split("/")) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return null;
            }
        }
        return rel;
    }

    private String requireFileApiRelative(String absolutePath) {
        String rel = toFileApiRelative(absolutePath);
        if (rel == null) {
            throw new IllegalArgumentException(
                    "Path not transferable via the runtime file API: " + absolutePath);
        }
        return rel;
    }

    private boolean fileApiEnabled() {
        String base = k8sState.getFileApiBaseDir();
        return base != null && !base.isBlank();
    }

    private String fileApiPath(String relative) {
        String base = k8sState.getFileApiBaseDir();
        return (base.endsWith("/") ? base : base + "/") + relative;
    }

    private String sessionHash() {
        return Integer.toHexString(Math.abs(k8sState.getSessionId().hashCode()));
    }

    /**
     * Temp archive name unique per transfer. Concurrent hydrate/persist calls on the same
     * sandbox must not share a name: with a deterministic name, one call's {@code rm -f}
     * cleanup deletes another call's archive between its upload and {@code tar -xpf},
     * failing the extraction with "Cannot open: No such file or directory".
     */
    private String tempArchiveName(String prefix) {
        return prefix + "-" + sessionHash() + "-" + UUID.randomUUID();
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }
}
