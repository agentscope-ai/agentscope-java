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
package io.agentscope.harness.agent.sandbox;

import java.nio.file.Path;

/**
 * Base exception for all sandbox operations.
 *
 * <p>Specialized subclasses are provided as static nested classes for common failure modes:
 * {@link SandboxConfigurationException}, {@link SandboxNotAllocatedException}, {@link SandboxRuntimeException},
 * {@link WorkspaceStartException}, {@link WorkspaceStopException},
 * {@link ExecException}, {@link ExecTimeoutException}, {@link SnapshotException}.
 */
public class SandboxException extends RuntimeException {

    private final SandboxErrorCode errorCode;
    private final String op;

    /**
     * Creates a sandbox exception with an error code and message.
     *
     * @param errorCode the error code classifying the failure
     * @param message human-readable description
     */
    public SandboxException(SandboxErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
        this.op = null;
    }

    /**
     * Creates a sandbox exception with an error code, message, and cause.
     *
     * @param errorCode the error code classifying the failure
     * @param message human-readable description
     * @param cause the underlying cause
     */
    public SandboxException(SandboxErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
        this.op = null;
    }

    /**
     * Creates a sandbox exception with an error code, operation name, message, and cause.
     *
     * @param errorCode the error code classifying the failure
     * @param op the operation that failed (e.g. "start", "exec", "persist")
     * @param message human-readable description
     * @param cause the underlying cause
     */
    public SandboxException(
            SandboxErrorCode errorCode, String op, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
        this.op = op;
    }

    /**
     * Returns the error code classifying this failure.
     *
     * @return the error code
     */
    public SandboxErrorCode getErrorCode() {
        return errorCode;
    }

    /**
     * Returns the operation name that failed, or {@code null} if not specified.
     *
     * @return operation name, may be null
     */
    public String getOp() {
        return op;
    }

    // ---- Specialized subclasses ----

    /**
     * The backend's owned state records no backing allocation, so the manager may create one
     * even under {@link SandboxReleasePolicy#RETAIN}. Only use this when the resource identity is
     * absent, such as after successful deletion; never for an unknown create outcome, a remote
     * lookup failure (including HTTP 404), or an unreachable retained resource.
     */
    public static class SandboxNotAllocatedException extends SandboxConfigurationException {

        /**
         * Creates an exception for an owned state with no backing allocation.
         *
         * @param message description of the unallocated state
         */
        public SandboxNotAllocatedException(String message) {
            super(message);
        }
    }

    /**
     * Thrown when sandbox configuration is invalid or missing (e.g. no client configured).
     */
    public static class SandboxConfigurationException extends SandboxException {

        /**
         * Creates a configuration exception.
         *
         * @param message description of the configuration problem
         */
        public SandboxConfigurationException(String message) {
            super(SandboxErrorCode.CONFIGURATION_ERROR, message);
        }

        /**
         * Creates a configuration exception with cause.
         *
         * @param message description of the configuration problem
         * @param cause the underlying cause
         */
        public SandboxConfigurationException(String message, Throwable cause) {
            super(SandboxErrorCode.CONFIGURATION_ERROR, message, cause);
        }
    }

    /**
     * Thrown for general sandbox runtime failures not covered by a more specific subclass.
     */
    public static class SandboxRuntimeException extends SandboxException {

        /**
         * Creates a runtime exception with an error code and message.
         *
         * @param errorCode the error code classifying the failure
         * @param message human-readable description
         */
        public SandboxRuntimeException(SandboxErrorCode errorCode, String message) {
            super(errorCode, message);
        }

        /**
         * Creates a runtime exception with an error code, message, and cause.
         *
         * @param errorCode the error code classifying the failure
         * @param message human-readable description
         * @param cause the underlying cause
         */
        public SandboxRuntimeException(
                SandboxErrorCode errorCode, String message, Throwable cause) {
            super(errorCode, message, cause);
        }

        /**
         * Creates a runtime exception with a message and cause.
         *
         * @param message human-readable description
         * @param cause the underlying cause
         */
        public SandboxRuntimeException(String message, Throwable cause) {
            super(SandboxErrorCode.WORKSPACE_START_ERROR, message, cause);
        }
    }

    /**
     * Thrown when the workspace backend fails to start.
     */
    public static class WorkspaceStartException extends SandboxException {

        private final Path path;

        /**
         * Creates a workspace-start exception.
         *
         * @param path the workspace path that could not be started
         * @param cause the underlying cause
         */
        public WorkspaceStartException(Path path, Throwable cause) {
            super(
                    SandboxErrorCode.WORKSPACE_START_ERROR,
                    "Failed to start workspace at: " + path,
                    cause);
            this.path = path;
        }

        /**
         * Returns the workspace path that failed to start.
         *
         * @return workspace path
         */
        public Path getPath() {
            return path;
        }
    }

    /**
     * Thrown when the workspace backend fails to stop.
     */
    public static class WorkspaceStopException extends SandboxException {

        private final Path path;

        /**
         * Creates a workspace-stop exception.
         *
         * @param path the workspace path that could not be stopped
         * @param cause the underlying cause
         */
        public WorkspaceStopException(Path path, Throwable cause) {
            super(
                    SandboxErrorCode.WORKSPACE_STOP_ERROR,
                    "Failed to stop workspace at: " + path,
                    cause);
            this.path = path;
        }

        /**
         * Returns the workspace path that failed to stop.
         *
         * @return workspace path
         */
        public Path getPath() {
            return path;
        }
    }

    /** Command submission was attempted, but its completion and exit code cannot be confirmed. */
    public static class ExecStatusUnknownException extends SandboxException {

        public ExecStatusUnknownException(String message, Throwable cause) {
            super(SandboxErrorCode.EXEC_STATUS_UNKNOWN, message, cause);
        }
    }

    /**
     * Thrown when a sandbox command exits with a non-zero exit code.
     */
    public static class ExecException extends SandboxException {

        private final int exitCode;
        private final String stdout;
        private final String stderr;
        private final boolean timedOut;
        private final boolean truncated;

        /**
         * Creates an exec exception.
         *
         * @param exitCode the process exit code
         * @param stdout captured standard output
         * @param stderr captured standard error
         */
        public ExecException(int exitCode, String stdout, String stderr) {
            this(exitCode, stdout, stderr, false);
        }

        public ExecException(int exitCode, String stdout, String stderr, boolean timedOut) {
            this(new ExecResult(exitCode, stdout, stderr, false), timedOut);
        }

        public ExecException(ExecResult result) {
            this(result, false);
        }

        private ExecException(ExecResult result, boolean timedOut) {
            super(
                    SandboxErrorCode.EXEC_NONZERO,
                    "Command exited with code " + result.exitCode() + ": " + result.stderr());
            this.exitCode = result.exitCode();
            this.stdout = result.stdout();
            this.stderr = result.stderr();
            this.timedOut = timedOut;
            this.truncated = result.truncated();
        }

        /**
         * Returns the process exit code.
         *
         * @return exit code
         */
        public int getExitCode() {
            return exitCode;
        }

        /**
         * Returns captured standard output.
         *
         * @return stdout
         */
        public String getStdout() {
            return stdout;
        }

        /**
         * Returns captured standard error.
         *
         * @return stderr
         */
        public String getStderr() {
            return stderr;
        }

        public boolean isTimedOut() {
            return timedOut;
        }

        public boolean isTruncated() {
            return truncated;
        }
    }

    /**
     * Thrown when a sandbox command times out.
     *
     * <p>The message carries only the timeout duration, never the command text: commands
     * are model-generated and may inline secrets, while the caller already holds the
     * command in its own context. This matches the official E2B SDKs' fixed timeout
     * wording.
     */
    public static class ExecTimeoutException extends SandboxException {

        /**
         * Creates an exec timeout exception.
         *
         * @param command the command that timed out (retained for signature
         *     compatibility; not included in the message)
         * @param timeoutSeconds the timeout that was exceeded
         */
        public ExecTimeoutException(String command, int timeoutSeconds) {
            super(SandboxErrorCode.EXEC_TIMEOUT, "Command timed out after " + timeoutSeconds + "s");
        }

        /**
         * Creates an exec timeout exception with the underlying timeout cause.
         *
         * @param command the command that timed out (not included in the message)
         * @param timeoutSeconds the timeout that was exceeded
         * @param cause the underlying timeout
         */
        public ExecTimeoutException(String command, int timeoutSeconds, Throwable cause) {
            super(
                    SandboxErrorCode.EXEC_TIMEOUT,
                    "Command timed out after " + timeoutSeconds + "s",
                    cause);
        }
    }

    /**
     * Thrown when a snapshot operation (persist or restore) fails.
     */
    public static class SnapshotException extends SandboxException {

        private final String snapshotId;

        /**
         * Creates a snapshot exception.
         *
         * @param snapshotId the snapshot identifier
         * @param message human-readable description
         * @param cause the underlying cause
         */
        public SnapshotException(String snapshotId, String message, Throwable cause) {
            super(SandboxErrorCode.SNAPSHOT_PERSIST_ERROR, message, cause);
            this.snapshotId = snapshotId;
        }

        /**
         * Creates a snapshot exception for a non-restorable snapshot.
         *
         * @param snapshotId the snapshot identifier
         */
        public SnapshotException(String snapshotId) {
            super(
                    SandboxErrorCode.SNAPSHOT_NOT_RESTORABLE,
                    "Snapshot is not restorable: " + snapshotId);
            this.snapshotId = snapshotId;
        }

        /**
         * Returns the snapshot identifier associated with this failure.
         *
         * @return snapshot id
         */
        public String getSnapshotId() {
            return snapshotId;
        }
    }
}
