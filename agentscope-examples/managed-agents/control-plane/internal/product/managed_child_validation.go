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
	"errors"
	"fmt"
	"io"
	"regexp"
	"slices"
	"strings"

	"github.com/gin-gonic/gin"
	"gopkg.in/yaml.v3"
)

type childIterations int

var errChildIterations = errors.New("maxIters must be an integer from 1 to 10000")

// yaml.v3 otherwise silently truncates floats when decoding into an int.
func (n *childIterations) UnmarshalYAML(node *yaml.Node) error {
	var value int
	if node.ShortTag() != "!!int" || node.Decode(&value) != nil {
		return errChildIterations
	}
	*n = childIterations(value)
	return nil
}

func decodeChildHeader(header string) (front subagentFrontmatter, body string, err error) {
	header, rest, closed := strings.Cut(header, "\n---")
	if !closed || rest != "" && !strings.HasPrefix(rest, "\n") {
		return front, "", errors.New("expected a closing --- line")
	}
	decoder := yaml.NewDecoder(strings.NewReader(header))
	decoder.KnownFields(true)
	if err := decoder.Decode(&front); err != nil {
		return front, "", err
	}
	var extra any
	if decoder.Decode(&extra) != io.EOF {
		return front, "", errors.New("expected one YAML document")
	}
	return front, strings.TrimSpace(rest), nil
}

type childDiagnostic struct {
	Path    string `json:"path"`
	Field   string `json:"field"`
	Message string `json:"message"`
}

func (d *childDiagnostic) Error() string {
	return fmt.Sprintf("%s (%s): %s", d.Path, d.Field, d.Message)
}

type managedChild struct {
	subagentFrontmatter
	body string
}

var childPath = regexp.MustCompile(`^subagents/[A-Za-z0-9][A-Za-z0-9_-]{0,63}\.md$`)

func parseManagedChild(path, text string) (managedChild, *childDiagnostic) {
	if !childPath.MatchString(path) {
		return managedChild{}, &childDiagnostic{path, "path", "expected subagents/<name>.md with a 1–64 character identifier"}
	}
	header, ok := strings.CutPrefix(strings.ReplaceAll(text, "\r\n", "\n"), "---\n")
	if !ok {
		return managedChild{}, &childDiagnostic{path, "frontmatter", "expected YAML frontmatter starting with ---"}
	}
	front, body, err := decodeChildHeader(header)
	if errors.Is(err, errChildIterations) || front.MaxIters != nil && (*front.MaxIters < 1 || *front.MaxIters > 10000) {
		return managedChild{}, &childDiagnostic{path, "maxIters", errChildIterations.Error()}
	}
	if err != nil {
		return managedChild{}, &childDiagnostic{path, "frontmatter", err.Error()}
	}
	switch front.Workspace.Mode {
	case "":
		front.Workspace.Mode = "isolated"
	case "isolated", "shared":
	default:
		return managedChild{}, &childDiagnostic{path, "workspace.mode", "expected isolated or shared"}
	}
	if front.Workspace.Path != "" {
		return managedChild{}, &childDiagnostic{path, "workspace.path", "Managed children do not support a custom workspace path"}
	}
	return managedChild{front, body}, nil
}

func addChildDiagnostics(response gin.H, path, markdown string) {
	if _, diagnostic := parseManagedChild(path, markdown); diagnostic != nil {
		response["diagnostics"] = []*childDiagnostic{diagnostic}
	}
}

// Check the same files at Managed publication and admission. Portable workspace
// revisions have no parent and retain their original provider-specific Markdown.
func managedChildren(files map[string]string, snapshot map[string]any, team bool) (map[string]managedChild, error) {
	children := map[string]managedChild{}
	var paths []string
	for path := range files {
		if strings.HasPrefix(path, "subagents/") {
			paths = append(paths, path)
		}
	}
	if len(paths) == 0 {
		return children, nil
	}
	if len(paths) > 64 {
		return nil, fmt.Errorf("subagents/: at most 64 child definitions are allowed")
	}
	var parent childParentTools
	raw, err := json.Marshal(gin.H{"tools": snapshot["tools"], "mcpServers": snapshot["mcpServers"]})
	if err != nil {
		return nil, err
	}
	if err := json.Unmarshal(raw, &parent); err != nil {
		return nil, err
	}
	slices.Sort(paths)
	for _, path := range paths {
		child, diagnostic := parseManagedChild(path, files[path])
		if diagnostic != nil {
			return nil, diagnostic
		}
		if child.Tools != nil {
			for _, name := range *child.Tools {
				if reason := parent.restriction(name, team); reason != "" {
					return nil, &childDiagnostic{path, "tools", fmt.Sprintf("%s: %s", name, reason)}
				}
			}
		}
		name := strings.TrimSuffix(strings.TrimPrefix(path, "subagents/"), ".md")
		children[name] = child
	}
	return children, nil
}

type childToolConfig struct {
	Name             string
	Enabled          any
	PermissionPolicy struct{ Type string }
}

// AgentSpecCodec decodes legacy Boolean fields through Jackson. Durable file
// grants still require a literal JSON true on their own named entry.
func (c childToolConfig) enabledOr(fallback bool) bool {
	switch v := c.Enabled.(type) {
	case bool:
		return v
	case string:
		s := strings.TrimSpace(v)
		if s == "" || s == "null" {
			return fallback
		}
		return strings.EqualFold(s, "true")
	case float64:
		return v != 0
	case nil:
		return fallback
	default:
		return false
	}
}

type childParentTools struct {
	Tools []struct {
		Type, MCPServerName string
		DefaultConfig       childToolConfig
		Configs             []childToolConfig
	}
	MCPServers []struct {
		Name                      string
		EnableTools, DisableTools []string
	}
}

// ManagedDefinitions builds sandbox tools from AgentSpecCodec's allow/deny
// lists. Durable file tools additionally require one explicit opt-in and a
// permitted policy. A named opt-in in a default-off group is valid.
func (p *childParentTools) restriction(name string, team bool) string {
	switch name {
	case workspaceReadFile, workspaceWriteFile, "execute", "read_file", "write_file":
		return p.builtinRestriction(name)
	case "request_review", "memory", "tool_batch":
		// Memory mounts and live MCP catalog entries can be supplied at admission.
		return ""
	case "team_create_issue":
		if team {
			return ""
		}
		return "only team roles can request this tool"
	}
	// A connection may end in an underscore and a remote name may begin with one.
	// Match the same qualified names Java constructs from the actual declarations.
	reason := "tool is unavailable to a Managed child"
	for _, server := range p.MCPServers {
		remote, matches := strings.CutPrefix(name, server.Name+"__")
		if !matches || remote == "" {
			continue
		}
		if slices.Contains(server.DisableTools, remote) || len(server.EnableTools) > 0 && !slices.Contains(server.EnableTools, remote) {
			reason = "tool excluded by parent MCP server"
			continue
		}
		reason = p.mcpRestriction(server.Name, remote)
		if reason == "" {
			break
		}
	}
	return reason
}

func (p *childParentTools) mcpRestriction(serverName, remote string) string {
	for _, set := range p.Tools {
		if set.Type != "mcp_toolset" || set.MCPServerName != serverName {
			continue
		}
		on := set.DefaultConfig.enabledOr(true)
		allowed := on
		for _, entry := range set.Configs {
			if entry.Name != remote {
				continue
			}
			if !entry.enabledOr(on) {
				return "parent disables this MCP tool"
			}
			allowed = true
		}
		if !allowed {
			return "parent disables this MCP tool"
		}
	}
	return "" // The Java loader checks the live catalog.
}

func (p *childParentTools) builtinRestriction(name string) string {
	var enabled, allowed, denied, wildcard bool
	defaultEnabled, policy, matches := true, "", 0
	for _, group := range p.Tools {
		if group.Type != "agent_toolset" {
			continue
		}
		defaultEnabled = group.DefaultConfig.enabledOr(true)
		for _, entry := range group.Configs {
			on := entry.enabledOr(defaultEnabled)
			if entry.Name == "*" && !on {
				wildcard = true
			}
			if productToHarnessToolName(entry.Name) != name {
				continue
			}
			matches++
			enabled = entry.Enabled == true
			allowed = allowed || on && !defaultEnabled
			denied = denied || !on
			policy = entry.PermissionPolicy.Type
			if policy == "" {
				policy = group.DefaultConfig.PermissionPolicy.Type
			}
		}
	}
	switch {
	case wildcard:
		return "parent disables tools with *"
	case isWorkspaceFileTool(name):
		switch {
		case matches > 1:
			return "duplicate parent tool configuration"
		case !enabled:
			return "parent must explicitly enable this file tool"
		case policy != "" && policy != "always_allow" && policy != "always_ask":
			return "parent permission policy does not grant this file tool"
		}
	case denied || !defaultEnabled && !allowed:
		return "parent disables this sandbox tool"
	}
	return ""
}

func (in ManagedDefinitionInput) validateChildSnapshot(snapshot gin.H) error {
	if in.PortableOnly {
		return nil
	}
	files := snapshot["definitionFiles"].(map[string]string) // agentSnapshot's publication image
	if _, err := managedChildren(files, snapshot, false); err != nil {
		return &ManagedServiceError{StatusCode: 400, Message: err.Error()}
	}
	return nil
}
