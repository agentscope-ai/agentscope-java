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
	"net/http/httptest"
	"reflect"
	"slices"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
)

func TestDurableWorkspaceFileToolPublication(t *testing.T) {
	s := resourceTestServer(t)
	s.cfg.WorkspaceRoot = t.TempDir()
	const owner = "file-tool-test"
	const environment = "local-test"
	resourceSQL(t, s, `INSERT INTO environments(environment_id,owner_id,name,type,created_at,updated_at) VALUES($1,$2,'test','local',1,1)`, environment, owner)
	router := gin.New()
	router.Use(func(c *gin.Context) { c.Set("resourceOwner", owner) })
	s.registerWorkspaces(router)
	s.registerAgentExtras(router)
	call := func(t *testing.T, method, path string, body any, status int) any {
		t.Helper()
		req := httptest.NewRequest(method, path, strings.NewReader(mustJSON(body)))
		req.Header.Set("Content-Type", "application/json")
		resp := httptest.NewRecorder()
		router.ServeHTTP(resp, req)
		if resp.Code != status {
			t.Fatalf("%s %s: %d %s", method, path, resp.Code, resp.Body.String())
		}
		return parseJSONRaw(resp.Body.String())
	}
	catalog := call(t, "GET", "/api/toolsets/builtin", nil, 200).([]any)
	entries := map[string]map[string]any{}
	for _, value := range catalog {
		e := value.(map[string]any)
		entries[e["id"].(string)] = e
	}
	for _, name := range []string{workspaceReadFile, workspaceWriteFile} {
		if e := entries[name]; e["requiresExplicitEnable"] != true || e["harnessName"] != name {
			t.Fatalf("catalog entry %s: %v", name, e)
		}
	}
	if entries["read"]["harnessName"] != "read_file" || entries["write"]["harnessName"] != "write_file" {
		t.Fatal("Hands aliases changed")
	}
	workspace := call(t, "POST", "/api/workspaces", gin.H{"name": "review"}, 200).(map[string]any)
	id := workspace["id"].(string)
	path := "/api/workspaces/" + id
	if strings.Contains(mustJSON(workspace["tools"]), "workspace_") {
		t.Fatal("new workspace enabled file tools")
	}
	invalidFiles := []gin.H{{"type": "agent_toolset", "configs": []gin.H{{"name": workspaceWriteFile, "enabled": "true"}}}}
	call(t, "POST", "/api/workspaces", gin.H{"name": "invalid", "tools": invalidFiles}, 400)
	call(t, "PATCH", path, gin.H{"tools": invalidFiles}, 400)
	// A workspace draft can declare an MCP toolset before its server is configured.
	draft := call(t, "POST", "/api/workspaces", gin.H{"name": "draft", "tools": []gin.H{{"type": "mcp_toolset", "mcpServerName": "later"}}}, 200).(map[string]any)
	call(t, "PATCH", "/api/workspaces/"+draft["id"].(string), gin.H{"tools": draft["tools"]}, 200)
	childGrants := map[string][]string{"inherit": nil, "none": {}, "read": {workspaceReadFile}}
	for _, tc := range []struct {
		name   string
		grants []string
	}{
		{"legacy", nil},
		{"reader", []string{workspaceReadFile}},
		{"writer", []string{workspaceWriteFile}},
		{"both", []string{workspaceReadFile, workspaceWriteFile}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			configs := []gin.H{{"name": "read", "enabled": true}, {"name": "write_file", "enabled": false}}
			for _, grant := range tc.grants {
				configs = append(configs, gin.H{"name": grant, "enabled": true, "permissionPolicy": gin.H{"type": "always_ask"}})
			}
			tools := []gin.H{{"type": "agent_toolset", "defaultConfig": gin.H{"enabled": true}, "configs": configs}}
			call(t, "PUT", path+"/tools", gin.H{"tools": tools}, 200)
			call(t, "PUT", path+"/tools", gin.H{"tools": invalidFiles}, 400)
			if got := call(t, "GET", path+"/tools", nil, 200).(map[string]any)["tools"]; mustJSON(got) != mustJSON(tools) {
				t.Fatalf("saved tools: %v", got)
			}
			if tc.name == "both" {
				for name, grants := range childGrants {
					call(t, "PUT", path+"/subagents/"+name, gin.H{"description": name, "tools": grants}, 200)
				}
				listed := call(t, "GET", path+"/subagents", nil, 200).([]any)
				if len(listed) != len(childGrants) {
					t.Fatalf("listed children: %v", listed)
				}
				for _, value := range listed {
					child := value.(map[string]any)
					want := childGrants[child["name"].(string)]
					if mustJSON(child["tools"]) != mustJSON(want) {
						t.Fatalf("listed child grant: %v, want %v", child, want)
					}
				}
			}
			revision := call(t, "POST", path+"/publish", nil, 200).(map[string]any)
			input := ManagedDefinitionInput{Name: tc.name, WorkspaceID: id, WorkspaceBinding: &WorkspaceBinding{Version: int(revision["version"].(float64))}}
			_, err := s.EnsureManagedDefinition(t.Context(), owner, tc.name, input)
			if err != nil {
				t.Fatal(err)
			}
			if got := call(t, "GET", "/api/agents/"+tc.name+"/tools/catalog/builtins", nil, 200); !reflect.DeepEqual(got, catalog) {
				t.Fatal("agent and workspace catalogs differ")
			}
			active := call(t, "GET", "/api/agents/"+tc.name+"/tools/active", nil, 200).(map[string]any)["tools"].([]any)
			names := []string{}
			for _, item := range active {
				names = append(names, item.(map[string]any)["name"].(string))
			}
			if !slices.Equal(names, append([]string{"read"}, tc.grants...)) {
				t.Fatalf("active tools: %v", names)
			}
			definition, err := s.RuntimeDefinition(t.Context(), owner, tc.name)
			if err != nil {
				t.Fatal(err)
			}
			resolved, err := s.ResolveManagedResourceSession(t.Context(), ManagedResourceConfiguration{OwnerID: owner, AgentID: tc.name, AgentVersion: 1, SessionID: "session", EnvironmentID: environment, Definition: json.RawMessage(mustJSON(definition))})
			if err != nil {
				t.Fatal(err)
			}
			if got := resolved["agentSnapshot"].(map[string]any)["tools"]; mustJSON(got) != mustJSON(tools) {
				t.Fatalf("session tools: %v", got)
			}
			if tc.name != "both" {
				return
			}
			children := resolved["childAgents"].(map[string]any)
			for name, value := range children {
				child := value.(map[string]any)
				wantGrants := childGrants[name]
				if mustJSON(child["toolNames"]) != mustJSON(wantGrants) {
					t.Fatalf("frozen child %s grant: %v, want %v", name, child["toolNames"], wantGrants)
				}
				got := child["agentSnapshot"].(map[string]any)["tools"].([]any)[0].(map[string]any)["configs"].([]any)
				for _, value := range got {
					entry := value.(map[string]any)
					id := entry["name"].(string)
					want := id == "read" || slices.Contains(wantGrants, id)
					if entry["enabled"] != want {
						t.Fatalf("child %s: %s enabled=%v, want %t", name, id, entry["enabled"], want)
					}
				}
			}
			if len(children) != len(childGrants) {
				t.Fatalf("children: %v", children)
			}
		})
	}
}

func TestDurableWorkspaceFileToolLegacySnapshot(t *testing.T) {
	tools := parseJSONRaw(`[{"type":"agent_toolset","defaultConfig":{"enabled":true},"configs":[{"name":"workspace_read_file","permissionPolicy":{"type":"always_allow"}},{"name":"workspace_write_file","enabled":true},{"name":"read_file"}]},{"type":"mcp_toolset","configs":[{"name":"workspace_read_file"}]}]`)
	spec := map[string]any{"tools": tools}
	normalizeWorkspaceFileTools(spec, nil)
	configs := tools.([]any)[0].(map[string]any)["configs"].([]any)
	if configs[0].(map[string]any)["enabled"] != false || configs[1].(map[string]any)["enabled"] != true || configs[2].(map[string]any)["enabled"] != nil {
		t.Fatal(spec)
	}
	mcp := tools.([]any)[1].(map[string]any)["configs"].([]any)[0].(map[string]any)
	if _, ok := mcp["enabled"]; ok {
		t.Fatal("MCP changed", mcp)
	}
	if err := validateManagedTools(parseJSONRaw(`[{"type":"agent_toolset","configs":[{"name":"workspace_read_file","enabled":true},{"name":"workspace_read_file","enabled":false}]}]`), nil); err == nil {
		t.Fatal("ambiguous grant accepted")
	}
}
