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
	"net/http/httptest"
	"os"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
)

func TestChildDraftDiagnosticsRetainOriginal(t *testing.T) {
	for _, tc := range []struct{ markdown, field string }{
		{"", "frontmatter"},
		{"---\rdescription: X\r---\r", "frontmatter"},
		{"---\r\ncustom: keep # comment\r\n---\r\n", "frontmatter"},
		{"---\nmaxIters: 10001\n---", "maxIters"},
		{"---\nmaxIters: 1.5\n---", "maxIters"},
		{"---\nmaxIters: 1.0\n---", "maxIters"},
		{"---\nworkspace: {mode: other}\n---", "workspace.mode"},
		{"---\nworkspace: {path: historical}\n---", "workspace.path"},
		{"---\r\nmaxIters: 10000 # comment\r\n---\r\na\rb\r\n", ""},
	} {
		const path = "subagents/child.md"
		info := parseSubagentMarkdown(tc.markdown)
		addChildDiagnostics(info, path, tc.markdown)
		if info["revision"] != contentDigest(tc.markdown) || info["markdown"] != tc.markdown {
			t.Fatalf("draft changed: %+v", info)
		}
		files := map[string]string{path: tc.markdown}
		_, err := managedChildren(files, nil, false)
		if tc.field == "" {
			if err != nil || info["diagnostics"] != nil {
				t.Fatal(info, err)
			}
			continue
		}
		diagnostic := info["diagnostics"].([]*childDiagnostic)[0]
		if diagnostic.Field != tc.field || diagnostic.Path != path || err == nil || err.Error() != diagnostic.Error() {
			t.Fatal(diagnostic, err)
		}
	}
}

func TestManagedChildFileGrantContract(t *testing.T) {
	raw, err := os.ReadFile("../../../agent-service/src/test/resources/managed-profile/child-file-grants.json")
	if err != nil {
		t.Fatal(err)
	}
	var cases []struct {
		Name, Error, Permission string
		Tools                   any
		Grants                  []string
	}
	if err := json.Unmarshal(raw, &cases); err != nil {
		t.Fatal(err)
	}
	for _, tc := range cases {
		t.Run(tc.Name, func(t *testing.T) {
			md := buildSubagentMarkdown(subagentUpsertReq{Description: "Child", Tools: tc.Grants})
			files := map[string]string{"subagents/review.md": md}
			snapshot := gin.H{"definitionFiles": files, "tools": tc.Tools}
			err := (ManagedDefinitionInput{}).validateChildSnapshot(snapshot)
			resolved := gin.H{"session": gin.H{}, "agentSnapshot": snapshot, "definitionFiles": files}
			freezeErr := freezeManagedWorkspaceChildren(resolved)
			if tc.Error != "" {
				var invalid *ManagedServiceError
				if !errors.As(err, &invalid) || freezeErr == nil || invalid.Message != freezeErr.Error() || !strings.Contains(err.Error(), tc.Error) || !strings.Contains(err.Error(), "subagents/review.md (tools)") {
					t.Fatalf("publication=%v admission=%v", err, freezeErr)
				}
				return
			}
			if err != nil || freezeErr != nil {
				t.Fatal(err, freezeErr)
			}
			child := resolved["childAgents"].(map[string]any)["review"].(map[string]any)
			if mustJSON(child["toolNames"]) != mustJSON(tc.Grants) {
				t.Fatal(child["toolNames"])
			}
			entries := workspaceFileConfigs(child["agentSnapshot"].(map[string]any)["tools"])
			if entries[0]["enabled"] != (tc.Permission != "") {
				t.Fatal(entries)
			}
		})
	}
}

func TestManagedChildWorkspacePublicationAndApply(t *testing.T) {
	s := resourceTestServer(t)
	s.cfg.WorkspaceRoot = t.TempDir()
	const owner, path = "child-test", "subagents/review.md"
	resourceSQL(t, s, `INSERT INTO workspaces(owner_id,workspace_id,name,head_version,created_at,updated_at) VALUES($1,'pack','Pack',1,1,1)`, owner)
	router := gin.New()
	router.Use(func(c *gin.Context) { c.Set("resourceOwner", owner) })
	s.registerWorkspaces(router)
	request := func(method, route string, data any) any {
		t.Helper()
		req := httptest.NewRequest(method, "/api/workspaces/pack"+route, strings.NewReader(mustJSON(data)))
		resp := httptest.NewRecorder()
		router.ServeHTTP(resp, req)
		if resp.Code != 200 {
			t.Fatalf("%s: %d %s", route, resp.Code, resp.Body.String())
		}
		return parseJSONRaw(resp.Body.String())
	}
	ctx := t.Context()
	input := ManagedDefinitionInput{Name: "Worker", WorkspaceID: "pack"}
	if _, err := s.EnsureManagedDefinition(ctx, owner, "worker", input); err != nil {
		t.Fatal(err)
	}
	extension := "---\r\ncustom: extension # keep\r\n---\r\n"
	first := request("PUT", "/subagents/review", gin.H{"markdown": extension}).(map[string]any)
	if first["diagnostics"] == nil || first["markdown"] != extension || first["revision"] != contentDigest(extension) {
		t.Fatal(first)
	}
	revision := request("POST", "/publish", nil).(map[string]any)
	ver := int(revision["version"].(float64))
	input.WorkspaceBinding = &WorkspaceBinding{Version: ver}
	checkFailure := func(id string, want string) {
		t.Helper()
		_, err := s.UpdateManagedDefinition(ctx, owner, id, input, 1)
		var validation *ManagedServiceError
		if !errors.As(err, &validation) || validation.StatusCode != 400 || !strings.Contains(err.Error(), path) || !strings.Contains(err.Error(), want) {
			t.Fatal(err)
		}
		current, err := s.ManagedDefinition(ctx, owner, id)
		if err != nil || current["version"] != 1 {
			t.Fatal(current, err)
		}
		versions, err := s.ManagedDefinitionVersions(ctx, owner, id)
		if err != nil || len(versions) != 1 {
			t.Fatal(versions, err)
		}
	}
	checkFailure("worker", "custom")
	if _, err := s.EnsureManagedDefinition(ctx, owner, "new-worker", input); err == nil {
		t.Fatal("invalid initial version")
	}
	if _, err := s.ManagedDefinition(ctx, owner, "new-worker"); !errors.Is(err, ErrManagedDefinitionNotFound) {
		t.Fatal(err)
	}
	input.PortableOnly = true
	if _, err := s.EnsureManagedDefinition(ctx, owner, "hosted", input); err != nil {
		t.Fatal(err)
	}
	input.PortableOnly = false
	// The unconditional old file API returns exactly its path. Dedicated reads diagnose the same bytes.
	md := "---\nmaxIters: 1.5\n---"
	legacy := request("PUT", "/file", gin.H{"path": path, "content": md}).(map[string]any)
	if len(legacy) != 1 || legacy["path"] != path {
		t.Fatal(legacy)
	}
	item := request("GET", "/subagents", nil).([]any)[0].(map[string]any)
	if item["diagnostics"] == nil || item["markdown"] != md || item["revision"] != contentDigest(md) {
		t.Fatal(item)
	}
	md = "---\ntools: [workspace_read_file]\n---"
	request("PUT", "/file", gin.H{"path": path, "content": md})
	allowed := parseJSONRaw(`[{"type":"agent_toolset","configs":[{"name":"workspace_read_file","enabled":true}]}]`)
	request("PUT", "/tools", gin.H{"tools": allowed})
	newRevision := request("POST", "/publish", nil).(map[string]any)
	input.WorkspaceBinding = &WorkspaceBinding{Version: int(newRevision["version"].(float64)), Overrides: []string{"tools"}}
	checkFailure("worker", "workspace_read_file")
	input.WorkspaceBinding.Overrides = nil
	updated, err := s.UpdateManagedDefinition(ctx, owner, "worker", input, 1)
	if err != nil || updated["version"] != 2 {
		t.Fatal(updated, err)
	}
	old, err := s.workspaceRevision(ctx, owner, "pack", ver)
	if err != nil || old.Files[path] != extension {
		t.Fatal(old, err)
	}
}

func TestManagedChildParentToolSelection(t *testing.T) {
	snapshot := gin.H{
		"tools": parseJSONRaw(`[
			{"type":"agent_toolset","defaultConfig":{"enabled":false},"configs":[{"name":"read","enabled":true}]},
			{"type":"mcp_toolset","mcpServerName":"docs","defaultConfig":{"enabled":false},"configs":[{"name":"lookup","enabled":true}]}
		]`),
		"mcpServers": parseJSONRaw(`[{"name":"docs","disableTools":["hidden"]}]`),
	}
	for _, tc := range []struct {
		tool    string
		allowed bool
	}{
		{"read_file", true}, {"write_file", false}, {"workspace_read_file", false},
		{"request_review", true}, {"docs__lookup", true}, {"docs__hidden", false},
		{"docs__other", false}, {"absent__lookup", false}, {"unknown", false}, {"team_create_issue", false},
	} {
		t.Run(tc.tool, func(t *testing.T) {
			files := map[string]string{"subagents/review.md": buildSubagentMarkdown(subagentUpsertReq{Tools: []string{tc.tool}})}
			_, err := managedChildren(files, snapshot, false)
			if (err == nil) != tc.allowed || err != nil && !strings.Contains(err.Error(), tc.tool) {
				t.Fatal(err)
			}
		})
	}
}

func TestManagedChildUsesConfiguredMCPPrefixAndLegacyBoolean(t *testing.T) {
	for _, tc := range []struct {
		name     string
		tool     string
		snapshot gin.H
		allowed  bool
	}{
		{"trailing underscore", "docs___read_file", gin.H{"mcpServers": []gin.H{{"name": "docs_", "enableTools": []string{"read_file"}}}}, true},
		{"overlapping prefixes", "docs___read_file", gin.H{"mcpServers": []gin.H{{"name": "docs", "disableTools": []string{"_read_file"}}, {"name": "docs_"}}}, true},
		{"unlisted remote", "docs___write_file", gin.H{"mcpServers": []gin.H{{"name": "docs_", "enableTools": []string{"read_file"}}}}, false},
		{"legacy disabled default", "read_file", gin.H{"tools": []gin.H{{"type": "agent_toolset", "defaultConfig": gin.H{"enabled": "false"}}}}, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			md := buildSubagentMarkdown(subagentUpsertReq{Description: "Child", Tools: []string{tc.tool}})
			_, err := managedChildren(map[string]string{"subagents/review.md": md}, tc.snapshot, false)
			if (err == nil) != tc.allowed {
				t.Fatalf("%s: %v", tc.tool, err)
			}
		})
	}
}
