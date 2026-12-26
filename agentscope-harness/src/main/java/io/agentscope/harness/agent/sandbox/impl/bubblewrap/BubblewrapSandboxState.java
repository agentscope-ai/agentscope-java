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

import io.agentscope.harness.agent.sandbox.SandboxState;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Serializable state for a Linux Bubblewrap ({@code bwrap}) backed {@link
 * io.agentscope.harness.agent.sandbox.Sandbox}.
 *
 * <p>Persists the host-side bind-mount directory allocations, sandbox workspace root, network
 * isolation flag, environment variables, and extra {@code bwrap} arguments so retained sandboxes
 * can resume directly against their allocated host directories or recover from snapshots if those
 * directories were removed.
 */
public class BubblewrapSandboxState extends SandboxState {

    /** Top-level SDK-allocated host directory owning {@code workspace/} and {@code tmp/}. */
    private String sandboxRootDir;

    /** Host directory bind-mounted read-write at {@link #workspaceRoot} inside {@code bwrap}. */
    private String hostWorkdir;

    /** Host directory bind-mounted read-write at {@code /tmp} inside {@code bwrap}. */
    private String hostTmpdir;

    /** Optional host directory bind-mounted at {@code /tmp/.agentscope-cache}. */
    private String hostCacheDir;

    /** Optional base directory under which SDK-owned sandbox directories are allocated. */
    private String hostBaseDir;

    /** Executable name or path for Bubblewrap (defaults to {@code "bwrap"}). */
    private String bwrapBinary = "bwrap";

    /** Sandbox-visible workspace mount point (defaults to {@code "/workspace"}). */
    private String workspaceRoot = "/workspace";

    /**
     * Whether host networking is shared inside {@code bwrap} ({@code --share-net}). Defaults to
     * {@code false} so network namespaces stay isolated under {@code --unshare-all}.
     */
    private boolean allowNetwork = false;

    /** Whether the SDK owns and deletes {@link #sandboxRootDir} upon {@code shutdown()}. */
    private boolean directoriesOwned = true;

    /** Additional environment variables exported inside the sandbox via {@code --setenv}. */
    private Map<String, String> environment = new LinkedHashMap<>();

    /** Additional raw flags inserted into {@code bwrap} invocations before {@code --}. */
    private List<String> additionalArgs = new ArrayList<>();

    public String getSandboxRootDir() {
        return sandboxRootDir;
    }

    public void setSandboxRootDir(String sandboxRootDir) {
        this.sandboxRootDir = sandboxRootDir;
    }

    public String getHostWorkdir() {
        return hostWorkdir;
    }

    public void setHostWorkdir(String hostWorkdir) {
        this.hostWorkdir = hostWorkdir;
    }

    public String getHostTmpdir() {
        return hostTmpdir;
    }

    public void setHostTmpdir(String hostTmpdir) {
        this.hostTmpdir = hostTmpdir;
    }

    public String getHostCacheDir() {
        return hostCacheDir;
    }

    public void setHostCacheDir(String hostCacheDir) {
        this.hostCacheDir = hostCacheDir;
    }

    public String getHostBaseDir() {
        return hostBaseDir;
    }

    public void setHostBaseDir(String hostBaseDir) {
        this.hostBaseDir = hostBaseDir;
    }

    public String getBwrapBinary() {
        return bwrapBinary;
    }

    public void setBwrapBinary(String bwrapBinary) {
        this.bwrapBinary = bwrapBinary;
    }

    public String getWorkspaceRoot() {
        return workspaceRoot;
    }

    public void setWorkspaceRoot(String workspaceRoot) {
        this.workspaceRoot = workspaceRoot;
    }

    public boolean isAllowNetwork() {
        return allowNetwork;
    }

    public void setAllowNetwork(boolean allowNetwork) {
        this.allowNetwork = allowNetwork;
    }

    public boolean isDirectoriesOwned() {
        return directoriesOwned;
    }

    public void setDirectoriesOwned(boolean directoriesOwned) {
        this.directoriesOwned = directoriesOwned;
    }

    public Map<String, String> getEnvironment() {
        return environment;
    }

    public void setEnvironment(Map<String, String> environment) {
        this.environment =
                environment != null ? new LinkedHashMap<>(environment) : new LinkedHashMap<>();
    }

    public List<String> getAdditionalArgs() {
        return additionalArgs;
    }

    public void setAdditionalArgs(List<String> additionalArgs) {
        this.additionalArgs =
                additionalArgs != null ? new ArrayList<>(additionalArgs) : new ArrayList<>();
    }
}
