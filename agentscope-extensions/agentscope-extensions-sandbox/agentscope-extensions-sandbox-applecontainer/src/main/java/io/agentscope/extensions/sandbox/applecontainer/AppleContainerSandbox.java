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
package io.agentscope.extensions.sandbox.applecontainer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.sandbox.AbstractBaseSandbox;
import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxFileTransfer;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** A Linux workspace managed by the Apple Container CLI. */
public class AppleContainerSandbox extends AbstractBaseSandbox implements SandboxFileTransfer {

    private static final int CONTAINER_CREATE_TIMEOUT_SECONDS = 120;
    private static final int CONTAINER_START_TIMEOUT_SECONDS = 60;
    private static final int LIFECYCLE_TIMEOUT_SECONDS = 30;
    private static final int TRANSFER_TIMEOUT_SECONDS = 120;
    private static final String SESSION_LABEL = "io.agentscope.session";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // Stage the complete script before running it, including scripts too large for argv.
    // Each Apple exec has its own process group. Forward termination to the whole group
    // so a timed-out script cannot keep writing to a retained workspace.
    private static final String EXEC_WRAPPER =
            """
            set -e
            script=$(mktemp)
            trap 'rm -f "$script"' EXIT
            trap 'rm -f "$script"; kill -KILL -$$' TERM INT HUP
            cat > "$script"
            [ "$(wc -c < "$script")" -eq "$1" ] || exit 125
            # Keep the script out of ls and grep even when TMPDIR is in the workspace.
            exec 3< "$script"
            rm -f "$script"
            trap - EXIT
            trap 'kill -KILL -$$' TERM INT HUP
            sh /proc/self/fd/3 &
            wait "$!"
            """;

    private final AppleContainerSandboxState state;
    private final AppleContainerCli cli;
    private final AppleContainerSandboxClientOptions replacement;
    private String activeId;
    private boolean createdDuringStart;
    private boolean probingWorkspace;

    AppleContainerSandbox(
            AppleContainerSandboxState state,
            AppleContainerCli cli,
            AppleContainerSandboxClientOptions replacement) {
        super(state);
        this.state = state;
        this.cli = cli;
        this.replacement = replacement;
    }

    @Override
    public void start() throws Exception {
        // Validate and apply the same entries, without freezing the caller's mutable
        // workspace or detaching its configuration after a failed start.
        WorkspaceSpec workspace = state.getWorkspaceSpec();
        if (workspace != null) {
            WorkspaceSpec copy = workspace.copy();
            copy.setEntries(Collections.unmodifiableMap(copy.getEntries()));
            state.setWorkspaceSpec(copy);
        }
        try {
            super.start();
        } finally {
            // A confirmed cold start can select a different root on the defensive copy.
            if (workspace != null
                    && !Objects.equals(workspace.getRoot(), state.getWorkspaceSpec().getRoot())) {
                workspace.setRoot(state.getWorkspaceSpec().getRoot());
            }
            state.setWorkspaceSpec(workspace);
        }
    }

    @Override
    protected void doPrepareSandbox() throws Exception {
        activeId = null;
        createdDuringStart = false;
        AppleContainerSandboxClient.validate(state);
        try {
            ContainerStatus status = inspect();
            if (status == ContainerStatus.MISSING) {
                createContainer();
            }
            if (status != ContainerStatus.RUNNING) {
                cli.run(CONTAINER_START_TIMEOUT_SECONDS, "start", state.getContainerId());
            }
            activeId = state.getContainerId();
        } catch (InterruptedException | SandboxException.SandboxConfigurationException e) {
            throw e;
        } catch (Exception e) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_START_ERROR,
                    "Failed to start Apple Container sandbox: " + e.getMessage(),
                    e);
        }
    }

    private void createContainer() throws Exception {
        if (state.getContainerId() != null && replacement != null) {
            AppleContainerSandboxClient.validateSettings(
                    replacement.getImage(), replacement.getWorkspaceRoot());
            state.setContainerId(null);
            state.setImage(replacement.getImage());
            state.getWorkspaceSpec().setRoot(replacement.getWorkspaceRoot());
            state.rememberWorkspaceRoot();
        }
        String id = "agentscope-" + UUID.randomUUID();
        // An interrupted CLI may already have allocated the container. Keep the generated
        // name for label-checked cleanup, but never claim a rejected create (e.g. a conflict).
        state.setContainerId(id);
        createdDuringStart = true;
        state.invalidateWorkspace();
        try {
            cli.run(
                    CONTAINER_CREATE_TIMEOUT_SECONDS,
                    "create",
                    "--name",
                    id,
                    "--label",
                    sessionLabel(),
                    "--init",
                    "--entrypoint",
                    "sh",
                    state.getImage(),
                    "-c",
                    "while :; do sleep 3600; done");
        } catch (SandboxException.ExecException e) {
            state.setContainerId(null);
            createdDuringStart = false;
            throw e;
        }
    }

    private String sessionLabel() {
        return SESSION_LABEL + "=" + state.getSessionId();
    }

    private ContainerStatus inspect() throws Exception {
        String id = state.getContainerId();
        if (id == null) {
            return ContainerStatus.MISSING;
        }
        ExecResult result =
                cli.run(
                        PROBE_TIMEOUT_SECONDS,
                        "list",
                        "--all",
                        "--label",
                        sessionLabel(),
                        "--format",
                        "json");
        JsonNode containers = MAPPER.readTree(result.stdout());
        if (result.truncated() || !containers.isArray()) {
            throw new IOException("Invalid Apple Container list response");
        }
        for (JsonNode container : containers) {
            if (!container.path("id").isTextual()) {
                throw new IOException("Missing id in Apple Container list response");
            }
            if (id.equals(container.path("id").asText())) {
                return switch (container.path("status").path("state").asText()) {
                    case "running" -> ContainerStatus.RUNNING;
                    case "stopped" -> ContainerStatus.STOPPED;
                    default -> throw new IOException("Unknown status for Apple container " + id);
                };
            }
        }
        return ContainerStatus.MISSING;
    }

    @Override
    public boolean isRunning() {
        return super.isRunning() && activeId != null;
    }

    @Override
    public void stop() throws Exception {
        // A cancelled call can reach stop() already interrupted. Save its snapshot before
        // DELETE destroys the container, then restore the caller's interrupt status.
        boolean interrupted = Thread.interrupted();
        try {
            super.stop();
        } finally {
            activeId = null;
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    protected boolean isSandboxAllocationCreatedDuringStart() {
        return createdDuringStart;
    }

    @Override
    public void cleanupAfterStartFailure() throws Exception {
        if (createdDuringStart) {
            shutdown();
        }
    }

    @Override
    public void shutdown() throws InterruptedException {
        boolean interrupted = Thread.interrupted();
        try {
            doDestroyWorkspace();
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_STOP_ERROR,
                    "Failed to delete Apple Container sandbox",
                    e);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    protected void doDestroyWorkspace() throws Exception {
        if (inspect() != ContainerStatus.MISSING) {
            cli.run(LIFECYCLE_TIMEOUT_SECONDS, "delete", "--force", state.getContainerId());
        }
        state.setContainerId(null);
        activeId = null;
        createdDuringStart = false;
        state.invalidateWorkspace();
    }

    @Override
    protected String getWorkspaceRoot() {
        return state.checkedWorkspaceRoot();
    }

    @Override
    protected void doSetupWorkspace() throws Exception {
        cli.run(
                LIFECYCLE_TIMEOUT_SECONDS,
                "exec",
                containerId(),
                "mkdir",
                "-p",
                getWorkspaceRoot());
    }

    private String containerId() {
        if (activeId == null || isStartFailed()) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.SANDBOX_CONNECTION_CLOSED,
                    "Apple Container sandbox has not been started");
        }
        return activeId;
    }

    @Override
    protected boolean probeWorkspaceRootForPreservedResume() throws Exception {
        // An externally managed sandbox can be started again while it is still running.
        probingWorkspace = true;
        try {
            return super.probeWorkspaceRootForPreservedResume();
        } finally {
            probingWorkspace = false;
        }
    }

    @Override
    protected ExecResult doExec(RuntimeContext runtimeContext, String command, int timeoutSeconds)
            throws Exception {
        if (probingWorkspace) {
            return runWorkspaceProbe(command, timeoutSeconds);
        }
        byte[] script = command.getBytes(StandardCharsets.UTF_8);
        List<String> args = new ArrayList<>(List.of("exec", "-i", "--workdir", getWorkspaceRoot()));
        state.getWorkspaceSpec()
                .getEnvironment()
                .forEach(
                        (name, value) -> {
                            args.add("--env");
                            args.add(name + "=" + value);
                        });
        args.addAll(
                List.of(
                        containerId(),
                        "sh",
                        "-c",
                        EXEC_WRAPPER,
                        "sh",
                        Integer.toString(script.length)));
        return cli.run(args, timeoutSeconds, new ByteArrayInputStream(script), null);
    }

    private ExecResult runWorkspaceProbe(String command, int timeoutSeconds) throws Exception {
        // TMPDIR may be the missing workspace itself. Run the base test from / without mktemp.
        // Only a confirmed exit 1 from the guest test permits restoring over the workspace.
        String probe =
                command + " || { rc=$?; [ \"$rc\" -eq 1 ] && printf missing; exit \"$rc\"; }";
        try {
            return cli.run(
                    timeoutSeconds, "exec", "--workdir", "/", containerId(), "sh", "-c", probe);
        } catch (SandboxException.ExecException e) {
            if (e.getExitCode() == 1
                    && (!"missing".equals(e.getStdout()) || !e.getStderr().isBlank())) {
                throw new SandboxException.ExecStatusUnknownException(
                        "Cannot verify Apple Container workspace", e);
            }
            throw e;
        }
    }

    @Override
    protected InputStream doPersistWorkspace() throws Exception {
        try {
            return createWorkspaceArchive();
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_ARCHIVE_WRITE_ERROR,
                    "Failed to archive Apple Container workspace",
                    e);
        }
    }

    private InputStream createWorkspaceArchive() throws Exception {
        Path archive = Files.createTempFile("agentscope-applecontainer-", ".tar");
        try {
            try (OutputStream output = Files.newOutputStream(archive)) {
                cli.run(
                        List.of(
                                "exec",
                                containerId(),
                                "tar",
                                "-cf",
                                "-",
                                "-C",
                                getWorkspaceRoot(),
                                "."),
                        TRANSFER_TIMEOUT_SECONDS,
                        null,
                        output);
            }
            return Files.newInputStream(archive, StandardOpenOption.DELETE_ON_CLOSE);
        } catch (Exception e) {
            Files.deleteIfExists(archive);
            throw e;
        }
    }

    @Override
    protected Optional<InputStream> openSnapshotArchive(SandboxSnapshot snapshot) throws Exception {
        return super.openSnapshotArchive(snapshot).map(AppleContainerCli::managedSnapshot);
    }

    @Override
    protected void doHydrateWorkspace(InputStream archive) throws Exception {
        try {
            cli.run(
                    List.of(
                            "exec",
                            "-i",
                            containerId(),
                            "tar",
                            "-xpf",
                            "-",
                            "-C",
                            getWorkspaceRoot()),
                    TRANSFER_TIMEOUT_SECONDS,
                    archive,
                    null);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_ARCHIVE_READ_ERROR,
                    "Failed to restore Apple Container workspace",
                    e);
        }
    }

    @Override
    public boolean supportsFileTransfer(String path) {
        try {
            resolveFile(path);
            return isRunning();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @Override
    public void uploadFile(String path, byte[] content) throws Exception {
        Objects.requireNonNull(content, "content");
        String id = containerId();
        String target = resolveFile(path);
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("File upload interrupted");
        }
        String parent = target.substring(0, target.lastIndexOf('/'));
        try {
            // container cp treats ':' as a container/path separator even in a guest filename.
            if (target.contains(":")) {
                uploadViaExec(id, parent, target, content);
                return;
            }
            Path temp = Files.createTempFile("agentscope-applecontainer-", ".bin");
            try {
                Files.write(temp, content);
                // cp would copy under the temporary name if the destination were a directory.
                cli.run(
                        LIFECYCLE_TIMEOUT_SECONDS,
                        "exec",
                        id,
                        "sh",
                        "-c",
                        "mkdir -p \"$1\" && test ! -d \"$2\"",
                        "sh",
                        parent,
                        target);
                cli.run(TRANSFER_TIMEOUT_SECONDS, "cp", temp.toString(), id + ":" + target);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | InterruptedException e) {
            throw transferFailure(e);
        }
    }

    private void uploadViaExec(String id, String parent, String target, byte[] content)
            throws Exception {
        // Only publish the file once the entire payload has reached the container.
        String script =
                """
                set -e
                mkdir -p "$1"
                test ! -d "$2"
                tmp=$(mktemp "$1/.upload-XXXXXX")
                trap 'rm -f "$tmp"' EXIT
                cat > "$tmp"
                [ "$(wc -c < "$tmp")" -eq "$3" ]
                if [ -f "$2" ] && [ ! -L "$2" ]; then
                    chmod "$(stat -c %a "$2")" "$tmp"
                fi
                mv -f "$tmp" "$2"
                """;
        cli.run(
                List.of(
                        "exec",
                        "-i",
                        id,
                        "sh",
                        "-c",
                        script,
                        "sh",
                        parent,
                        target,
                        Integer.toString(content.length)),
                TRANSFER_TIMEOUT_SECONDS,
                new ByteArrayInputStream(content),
                null);
    }

    @Override
    public byte[] downloadFile(String path) throws Exception {
        String id = containerId();
        String target = resolveFile(path);
        try {
            // Pipes and devices (including symlinks to them) need not reach EOF.
            String script =
                    """
                    test -f "$1" || { echo 'Not a regular file' >&2; exit 1; }
                    exec cat "$1"
                    """;
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            cli.run(
                    List.of("exec", id, "sh", "-c", script, "sh", target),
                    TRANSFER_TIMEOUT_SECONDS,
                    null,
                    output);
            return output.toByteArray();
        } catch (IOException | InterruptedException e) {
            throw transferFailure(e);
        }
    }

    // SandboxBackedFilesystem uses the exception message as the batch response's error.
    // A null message would turn a failed transfer into a successful result.
    private static IOException transferFailure(Exception failure) {
        if (failure instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            InterruptedIOException interrupted =
                    new InterruptedIOException("Apple Container file transfer interrupted");
            interrupted.initCause(failure);
            return interrupted;
        }
        if (failure instanceof IOException io && io.getMessage() != null) {
            return io;
        }
        return new IOException("Apple Container file transfer failed", failure);
    }

    private String resolveFile(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("Path must identify a file");
        }
        String root = getWorkspaceRoot() + "/";
        String relative = path.startsWith(root) ? path.substring(root.length()) : path;
        while (relative.startsWith("./")) {
            relative = relative.substring(2);
        }
        if (relative.startsWith("/") || !isValidPath(relative)) {
            throw new IllegalArgumentException("Invalid Apple Container workspace file: " + path);
        }
        return root + relative;
    }

    static boolean isValidPath(String path) {
        if (path.indexOf('\0') >= 0 || path.contains("\\")) {
            return false;
        }
        String value = path.startsWith("/") ? path.substring(1) : path;
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return true;
    }

    private enum ContainerStatus {
        RUNNING,
        STOPPED,
        MISSING
    }
}
