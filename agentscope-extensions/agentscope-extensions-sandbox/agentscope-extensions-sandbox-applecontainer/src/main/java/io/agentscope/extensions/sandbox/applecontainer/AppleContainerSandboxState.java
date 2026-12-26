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

import com.fasterxml.jackson.annotation.JsonTypeName;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxState;

/** Persisted identity and image used to resume or recreate an Apple Container sandbox. */
@JsonTypeName("applecontainer")
public class AppleContainerSandboxState extends SandboxState {

    private String containerId;
    private String image;

    // The persisted manifest contains the root. Remember it before SandboxManager replaces
    // the manifest with the current call's workspace configuration.
    private String previousWorkspaceRoot;

    String previousWorkspaceRoot() {
        return previousWorkspaceRoot;
    }

    String checkedWorkspaceRoot() {
        String root = getWorkspaceSpec() == null ? null : getWorkspaceSpec().getRoot();
        // Revocation is relative to the current root. Switching it on a live allocation
        // would leave previously granted files accessible under the original path.
        if (containerId != null
                && previousWorkspaceRoot != null
                && !previousWorkspaceRoot.equals(root)) {
            throw new SandboxException.SandboxConfigurationException(
                    "Delete the existing Apple Container sandbox before changing workspaceRoot");
        }
        return root;
    }

    void rememberWorkspaceRoot() {
        String root = checkedWorkspaceRoot();
        if (previousWorkspaceRoot != null && !previousWorkspaceRoot.equals(root)) {
            invalidateWorkspace();
        }
        previousWorkspaceRoot = root;
    }

    void invalidateWorkspace() {
        setWorkspaceRootReady(false);
        setWorkspaceProjectionHash(null);
        setProjectedWorkspacePaths(null);
    }

    public String getContainerId() {
        return containerId;
    }

    public void setContainerId(String containerId) {
        this.containerId = containerId;
    }

    public String getImage() {
        return image;
    }

    public void setImage(String image) {
        this.image = image;
    }
}
