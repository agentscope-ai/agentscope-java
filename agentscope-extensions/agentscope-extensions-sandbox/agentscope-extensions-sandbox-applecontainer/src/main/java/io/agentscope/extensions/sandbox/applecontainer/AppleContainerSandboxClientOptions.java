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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonTypeName;
import io.agentscope.harness.agent.sandbox.SandboxClient;
import io.agentscope.harness.agent.sandbox.SandboxClientOptions;

/** Image and in-container workspace for the Apple Container sandbox. */
@JsonTypeName("applecontainer")
public class AppleContainerSandboxClientOptions extends SandboxClientOptions {

    static final String DEFAULT_IMAGE = "alpine:3.23";

    private String image = DEFAULT_IMAGE;
    private String workspaceRoot = "/workspace";

    @Override
    @JsonIgnore
    public String getType() {
        return "applecontainer";
    }

    @Override
    public SandboxClient<AppleContainerSandboxClientOptions> createClient() {
        return new AppleContainerSandboxClient();
    }

    public String getImage() {
        return image;
    }

    public void setImage(String image) {
        this.image = image;
    }

    public AppleContainerSandboxClientOptions image(String image) {
        setImage(image);
        return this;
    }

    @Override
    public String getWorkspaceRoot() {
        return workspaceRoot;
    }

    public void setWorkspaceRoot(String workspaceRoot) {
        this.workspaceRoot = workspaceRoot;
    }

    public AppleContainerSandboxClientOptions workspaceRoot(String workspaceRoot) {
        setWorkspaceRoot(workspaceRoot);
        return this;
    }
}
