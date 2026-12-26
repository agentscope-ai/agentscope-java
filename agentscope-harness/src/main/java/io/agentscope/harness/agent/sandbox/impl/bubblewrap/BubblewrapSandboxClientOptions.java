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

import io.agentscope.harness.agent.sandbox.SandboxClient;
import io.agentscope.harness.agent.sandbox.SandboxClientOptions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Configuration options for the Linux Bubblewrap ({@code bwrap}) local sandbox backend.
 *
 * <p>Executes commands inside isolated Linux namespaces ({@code --unshare-all}, private {@code
 * /proc} and {@code /dev}, read-write workspace and {@code /tmp} bind mounts, read-only system
 * mounts) with zero container-daemon overhead. Network access remains isolated by default ({@code
 * allowNetwork == false}).
 */
public class BubblewrapSandboxClientOptions extends SandboxClientOptions {

    private String bwrapBinary = "bwrap";
    private String workspaceRoot = "/workspace";
    private boolean workspaceRootExplicitlySet = false;
    private boolean allowNetwork = false;
    private String hostBaseDir;
    private String hostCacheDir;
    private Map<String, String> environment = new LinkedHashMap<>();
    private List<String> additionalArgs = new ArrayList<>();

    @Override
    public String getType() {
        return "bubblewrap";
    }

    @Override
    public SandboxClient<BubblewrapSandboxClientOptions> createClient() {
        return new BubblewrapSandboxClient();
    }

    public String getBwrapBinary() {
        return bwrapBinary;
    }

    public BubblewrapSandboxClientOptions bwrapBinary(String bwrapBinary) {
        this.bwrapBinary = bwrapBinary;
        return this;
    }

    public void setBwrapBinary(String bwrapBinary) {
        this.bwrapBinary = bwrapBinary;
    }

    public String getWorkspaceRoot() {
        return workspaceRoot;
    }

    public BubblewrapSandboxClientOptions workspaceRoot(String workspaceRoot) {
        this.workspaceRoot = workspaceRoot;
        this.workspaceRootExplicitlySet = true;
        return this;
    }

    public void setWorkspaceRoot(String workspaceRoot) {
        this.workspaceRoot = workspaceRoot;
        this.workspaceRootExplicitlySet = true;
    }

    public boolean isWorkspaceRootExplicitlySet() {
        return workspaceRootExplicitlySet;
    }

    public boolean isAllowNetwork() {
        return allowNetwork;
    }

    public BubblewrapSandboxClientOptions allowNetwork(boolean allowNetwork) {
        this.allowNetwork = allowNetwork;
        return this;
    }

    public void setAllowNetwork(boolean allowNetwork) {
        this.allowNetwork = allowNetwork;
    }

    public String getHostBaseDir() {
        return hostBaseDir;
    }

    public BubblewrapSandboxClientOptions hostBaseDir(String hostBaseDir) {
        this.hostBaseDir = hostBaseDir;
        return this;
    }

    public void setHostBaseDir(String hostBaseDir) {
        this.hostBaseDir = hostBaseDir;
    }

    public String getHostCacheDir() {
        return hostCacheDir;
    }

    public BubblewrapSandboxClientOptions hostCacheDir(String hostCacheDir) {
        this.hostCacheDir = hostCacheDir;
        return this;
    }

    public void setHostCacheDir(String hostCacheDir) {
        this.hostCacheDir = hostCacheDir;
    }

    public Map<String, String> getEnvironment() {
        return environment;
    }

    public BubblewrapSandboxClientOptions environment(Map<String, String> environment) {
        setEnvironment(environment);
        return this;
    }

    public void setEnvironment(Map<String, String> environment) {
        this.environment =
                environment != null ? new LinkedHashMap<>(environment) : new LinkedHashMap<>();
    }

    public List<String> getAdditionalArgs() {
        return additionalArgs;
    }

    public BubblewrapSandboxClientOptions additionalArgs(String... args) {
        if (args != null) {
            for (String arg : args) {
                if (arg != null && !arg.isBlank()) {
                    this.additionalArgs.add(arg);
                }
            }
        }
        return this;
    }

    public void setAdditionalArgs(List<String> additionalArgs) {
        this.additionalArgs = new ArrayList<>();
        if (additionalArgs != null) {
            for (String arg : additionalArgs) {
                if (arg != null && !arg.isBlank()) {
                    this.additionalArgs.add(arg);
                }
            }
        }
    }
}
