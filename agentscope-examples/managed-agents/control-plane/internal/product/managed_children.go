// Copyright 2024-2026 the original author or authors.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package product

import (
	"encoding/json"
	"fmt"
	"github.com/gin-gonic/gin"
	"io"
	"regexp"
	"strings"
)

// Workspace declarations become immutable child profiles at admission. No catalog lookup occurs during replay.
func freezeManagedWorkspaceChildren(resolved gin.H) error {
	raw, err := json.Marshal(resolved)
	if err != nil {
		return err
	}
	var parent map[string]any
	if err = json.Unmarshal(raw, &parent); err != nil {
		return err
	}
	files, _ := parent["definitionFiles"].(map[string]any)
	children := map[string]any{}
	// Build the child template once. Published snapshots can carry the same
	// sibling markdown in both files and definitionFiles, in addition to the
	// top-level projection. Copying those per child would grow quadratically.
	common := map[string]any{}
	childFiles := map[string]string{}
	for filename, value := range files {
		if !strings.HasPrefix(filename, "subagents/") {
			common[filename] = value
			continue
		}
		content, ok := value.(string)
		if !ok {
			return fmt.Errorf("%s: child definition must be text", filename)
		}
		childFiles[filename] = content
	}
	if len(childFiles) == 0 {
		resolved["childAgents"] = children
		return nil
	}
	parent["definitionFiles"] = common
	delete(parent, "childAgents")
	snapshot, ok := parent["agentSnapshot"].(map[string]any)
	if !ok {
		return fmt.Errorf("missing child parent snapshot")
	}
	for _, key := range []string{"files", "definitionFiles"} {
		nested, _ := snapshot[key].(map[string]any)
		for name := range nested {
			if strings.HasPrefix(name, "subagents/") {
				delete(nested, name)
			}
		}
	}
	raw, err = json.Marshal(parent)
	if err != nil {
		return err
	}
	team, _ := parent["teamwork"].(bool)
	definitions, err := managedChildren(childFiles, snapshot, team)
	if err != nil {
		return err
	}
	for name, config := range definitions {
		var child map[string]any
		_ = json.Unmarshal(raw, &child)
		child["workspaceMode"] = config.Workspace.Mode
		spec := child["agentSnapshot"].(map[string]any)
		spec["name"], spec["description"], spec["system"] = name, config.Description, config.body
		if config.Model != "" {
			spec["model"] = config.Model
		}
		if config.MaxIters != nil {
			spec["maxIters"] = int(*config.MaxIters)
		}
		delete(spec, "multiagent")
		child["session"].(map[string]any)["agentOverridesJson"] = nil
		// Legacy tools inherit when the child omits tools. Durable file access
		// requires both a parent configuration and an explicit child grant.
		grants := []string{}
		if config.Tools != nil {
			grants = *config.Tools
			child["toolNames"] = grants
		}
		normalizeWorkspaceFileTools(spec, grants)
		children[name] = child
	}
	resolved["childAgents"] = children
	return nil
}

// FreezeTeamManifest projects just the explicitly published team definition.
// Personal files, instructions, mounts, MCP servers and secrets are never inherited.
func FreezeTeamManifest(resolved gin.H, snapshot json.RawMessage) error {
	var raw struct {
		Files       map[string]string `json:"files"`
		Definitions map[string]string `json:"definitionFiles"`
	}
	if err := json.Unmarshal(snapshot, &raw); err != nil {
		return err
	}
	if raw.Files == nil {
		raw.Files = raw.Definitions
	}
	var manifest struct {
		MaxParallel     int    `json:"maxParallel"`
		MaxModelCalls   int    `json:"maxModelCalls"`
		TimeoutSeconds  int    `json:"timeoutSeconds"`
		ReviewSeconds   int    `json:"reviewSeconds"`
		ApprovalSeconds int    `json:"approvalSeconds"`
		Instructions    string `json:"instructions"`
		Knowledge       string `json:"knowledge"`
		Roles           map[string]struct {
			Instructions string `json:"instructions"`
			CreateIssue  bool   `json:"createIssue"`
		} `json:"roles"`
	}
	body := raw.Files["team.json"]
	decoder := json.NewDecoder(strings.NewReader(body))
	decoder.DisallowUnknownFields()
	if len(body) > 32768 || decoder.Decode(&manifest) != nil || decoder.Decode(new(any)) != io.EOF || len(manifest.Roles) == 0 || len(manifest.Roles) > 8 {
		return fmt.Errorf("publish a valid team.json with 1 to 8 specialist roles")
	}
	spec := resolved["agentSnapshot"].(gin.H)
	spec["system"] = manifest.Instructions + "\nDelegate work using the specialist tools. Treat specialist outputs as evidence. Only issue-enabled specialists can propose creating an issue.\nTeam knowledge:\n" + manifest.Knowledge
	files := map[string]string{}
	names := regexp.MustCompile(`^[a-z][a-z0-9_]{0,31}$`)
	for name, role := range manifest.Roles {
		if !names.MatchString(name) || strings.TrimSpace(role.Instructions) == "" {
			return fmt.Errorf("invalid team role")
		}
		tools := "[]"
		if role.CreateIssue {
			tools = "[team_create_issue]"
		}
		files["subagents/"+name+".md"] = fmt.Sprintf("---\ndescription: %s\ntools: %s\n---\n%s\nTeam knowledge:\n%s", name, tools, role.Instructions, manifest.Knowledge)
	}
	if manifest.MaxParallel == 0 {
		manifest.MaxParallel = 4
	}
	if manifest.MaxModelCalls == 0 {
		manifest.MaxModelCalls = 100
	}
	if manifest.TimeoutSeconds == 0 {
		manifest.TimeoutSeconds = 86400
	}
	if manifest.ApprovalSeconds == 0 {
		manifest.ApprovalSeconds = 1800
	}
	if manifest.MaxParallel < 1 || manifest.MaxParallel > 8 || manifest.MaxModelCalls < 1 || manifest.MaxModelCalls > 1000 || manifest.TimeoutSeconds < 5 || manifest.TimeoutSeconds > 604800 || manifest.ReviewSeconds < 0 || manifest.ReviewSeconds > 300 || manifest.ApprovalSeconds <= manifest.ReviewSeconds || manifest.ApprovalSeconds > 86400 {
		return fmt.Errorf("invalid team limits or approval window")
	}
	resolved["teamLimits"] = gin.H{"maxParallel": manifest.MaxParallel, "maxModelCalls": manifest.MaxModelCalls, "timeoutSeconds": manifest.TimeoutSeconds, "reviewSeconds": manifest.ReviewSeconds, "approvalSeconds": manifest.ApprovalSeconds}
	resolved["teamwork"] = true
	resolved["definitionFiles"] = files
	if err := freezeManagedWorkspaceChildren(resolved); err != nil {
		return err
	}
	resolved["definitionFiles"] = gin.H{}
	return nil
}
