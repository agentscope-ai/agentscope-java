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
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
)

func TestWorkspaceDraftConditionalSaves(t *testing.T) {
	s := resourceTestServer(t)
	s.cfg.WorkspaceRoot = t.TempDir()
	const owner = "draft-owner"
	routerFor := func(replica *Server) *gin.Engine {
		router := gin.New()
		router.Use(func(c *gin.Context) { c.Set("resourceOwner", owner) })
		replica.registerWorkspaces(router)
		replica.registerWorkspace(router)
		return router
	}
	router := routerFor(s)
	send := func(router *gin.Engine, method, path string, body gin.H) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(mustJSON(body)))
		req.Header.Set("Content-Type", "application/json")
		resp := httptest.NewRecorder()
		router.ServeHTTP(resp, req)
		return resp
	}
	request := func(method, path string, body gin.H) *httptest.ResponseRecorder {
		return send(router, method, path, body)
	}
	call := func(t *testing.T, method, path string, body gin.H, status int) map[string]any {
		t.Helper()
		resp := request(method, path, body)
		if resp.Code != status {
			t.Fatalf("%s %s: got %d %s", method, path, resp.Code, resp.Body.String())
		}
		obj, _ := parseJSONRaw(resp.Body.String()).(map[string]any)
		return obj
	}
	// A pre-existing draft with nullable declarations and a non-initial head.
	const path = "/api/workspaces/pack"
	resourceSQL(t, s, `INSERT INTO workspaces(owner_id,workspace_id,name,head_version,created_at,updated_at)
		VALUES ($1,'pack','Pack',7,1,1)`, owner)
	original := call(t, "GET", path+"/tools", nil, 200)
	if original["version"] != float64(7) {
		t.Fatal(original)
	}
	t.Run("only one editor can replace the same version", func(t *testing.T) {
		responses := make(chan *httptest.ResponseRecorder, 2)
		for _, name := range []string{"crm", "docs"} {
			go func() {
				body := gin.H{"expectedVersion": original["version"], "tools": []gin.H{{"type": "mcp_toolset", "mcpServerName": name}},
					"mcpServers": []gin.H{{"name": name, "url": "https://example.test/mcp"}}}
				responses <- request("PUT", path+"/tools", body)
			}()
		}
		codes := map[int]int{}
		var winner any
		for range 2 {
			resp := <-responses
			codes[resp.Code]++
			if resp.Code == 200 {
				winner = parseJSONRaw(resp.Body.String())
			}
		}
		if codes[200] != 1 || codes[409] != 1 {
			t.Fatalf("two writes with the same version: %v", codes)
		}
		latest := call(t, "GET", path+"/tools", nil, 200)
		if mustJSON(latest) != mustJSON(winner) || latest["version"] != float64(8) {
			t.Fatalf("stored draft: %v, winning response: %v", latest, winner)
		}
		call(t, "PATCH", path, gin.H{"description": "Edited metadata"}, 200)
		meta := call(t, "GET", path+"/tools", nil, 200)
		if mustJSON(meta["tools"]) != mustJSON(latest["tools"]) || mustJSON(meta["mcpServers"]) != mustJSON(latest["mcpServers"]) {
			t.Fatalf("metadata edit changed definitions: %v", meta)
		}
		legacy := call(t, "PUT", path+"/tools", gin.H{"tools": []gin.H{}, "mcpServers": []gin.H{}}, 200)
		call(t, "PUT", path+"/tools", gin.H{"expectedVersion": meta["version"], "tools": latest["tools"], "mcpServers": latest["mcpServers"]}, 409)
		call(t, "PUT", path+"/tools", gin.H{"expectedVersion": legacy["version"], "tools": latest["tools"]}, 400)
		call(t, "PUT", path+"/tools", gin.H{"expectedVersion": legacy["version"], "tools": latest["tools"], "mcpServers": latest["mcpServers"]}, 200)
	})

	if _, err := s.EnsureManagedDefinition(t.Context(), owner, "agent", ManagedDefinitionInput{Name: "Agent"}); err != nil {
		t.Fatal(err)
	}
	for _, base := range []string{path, "/api/agents/agent/workspace"} {
		t.Run(base, func(t *testing.T) {
			const name = "reader"
			child := base + "/subagents/" + name
			first := call(t, "PUT", child, gin.H{"createOnly": true, "description": "Review", "tools": []string{}}, 200)
			if base == path {
				// Another control-plane instance may not have a local file mirror.
				if err := os.Remove(filepath.Join(s.workspaceDiskRoot(owner, "pack"), "subagents", name+".md")); err != nil {
					t.Fatal(err)
				}
			}
			call(t, "PUT", child, gin.H{"createOnly": true, "description": "New child"}, 409)
			inherited := call(t, "PUT", child, gin.H{"expectedRevision": first["revision"], "description": "Inherit"}, 200)
			if _, hasTools := inherited["tools"]; hasTools || first["revision"] == inherited["revision"] {
				t.Fatalf("expected omitted grant and changed revision: %v", inherited)
			}
			call(t, "PUT", child, gin.H{"expectedRevision": first["revision"], "description": "Stale", "tools": []string{"workspace_write_file"}}, 409)
			none := call(t, "PUT", child, gin.H{"expectedRevision": inherited["revision"], "description": "Empty", "tools": []string{}}, 200)
			if mustJSON(none["tools"]) != "[]" {
				t.Fatal(none)
			}
			reply := request("GET", base+"/subagents", nil)
			list := parseJSONRaw(reply.Body.String()).([]any)
			info := list[0].(map[string]any)
			if info["revision"] != none["revision"] || mustJSON(info["tools"]) != "[]" {
				t.Fatal(info)
			}
			if base == path {
				md, err := os.ReadFile(filepath.Join(s.workspaceDiskRoot(owner, "pack"), "subagents", name+".md"))
				if err != nil || contentDigest(string(md)) != info["revision"] {
					t.Fatalf("disk mirror mismatched saved child: %v", err)
				}
			} else {
				call(t, "POST", base+"/subagents/from-agent", gin.H{"sourceAgentId": "agent", "name": name}, 409)
			}
		})
	}
	t.Run("recreate after another replica deletes", func(t *testing.T) {
		replica := &Server{db: s.db, cfg: s.cfg}
		replica.cfg.WorkspaceRoot = t.TempDir()
		other := routerFor(replica)
		child := path + "/subagents/cross-replica"
		first := call(t, "PUT", child, gin.H{"createOnly": true, "description": "Original"}, 200)
		deleted := send(other, "DELETE", child+"?expectedRevision="+first["revision"].(string), nil)
		if deleted.Code != 204 {
			t.Fatalf("delete: %d %s", deleted.Code, deleted.Body.String())
		}
		mirror := filepath.Join(s.workspaceDiskRoot(owner, "pack"), "subagents", "cross-replica.md")
		if !fileExists(mirror) {
			t.Fatal("expected stale file in the first replica")
		}
		call(t, "PUT", child, gin.H{"createOnly": true, "description": "Replacement"}, 200)
		call(t, "PUT", child, gin.H{"createOnly": true, "description": "Duplicate"}, 409)
	})

	t.Run("raw markdown and revision preconditions", func(t *testing.T) {
		child := path + "/subagents/raw"
		md := "---\r\ndescription: 'Review' # keep\r\nproviderSpecific: true\r\n---\r\n\r\n  body  \r\n"
		saved := call(t, "PUT", child, gin.H{"createOnly": true, "markdown": md}, 200)
		revision := contentDigest(md)
		if saved["markdown"] != md || saved["revision"] != revision {
			t.Fatal(saved)
		}
		items := parseJSONRaw(request("GET", path+"/subagents", nil).Body.String()).([]any)
		found := false
		for _, item := range items {
			child := item.(map[string]any)
			if child["name"] == "raw" {
				found = child["markdown"] == md && child["revision"] == revision
			}
		}
		if !found {
			t.Fatal("missing exact draft from list", items)
		}
		call(t, "PUT", child, gin.H{"createOnly": true, "markdown": "duplicate"}, 409)
		updated := call(t, "PUT", child, gin.H{"expectedRevision": revision, "markdown": ""}, 200)
		if updated["markdown"] != "" || updated["revision"] != contentDigest("") {
			t.Fatal(updated)
		}
		call(t, "PUT", child, gin.H{"expectedRevision": revision, "markdown": "stale"}, 409)
		head := call(t, "GET", path, nil, 200)["version"].(float64)
		call(t, "DELETE", child+"?expectedRevision=", nil, 400)
		call(t, "DELETE", child+"?expectedRevision="+revision, nil, 409)
		if after := call(t, "GET", path, nil, 200)["version"]; after != head {
			t.Fatalf("stale delete changed workspace head from %v to %v", head, after)
		}
		call(t, "DELETE", child+"?expectedRevision="+updated["revision"].(string), nil, 204)
		if after := call(t, "GET", path, nil, 200)["version"]; after != head+1 {
			t.Fatalf("successful delete advanced head from %v to %v", head, after)
		}
		call(t, "DELETE", child+"?expectedRevision="+updated["revision"].(string), nil, 409)
		call(t, "DELETE", child, nil, 204)
	})

	t.Run("conditional delete races edit", func(t *testing.T) {
		child := path + "/subagents/race"
		old := call(t, "PUT", child, gin.H{"markdown": "first"}, 200)["revision"].(string)
		results := make(chan int, 2)
		go func() { results <- request("DELETE", child+"?expectedRevision="+old, nil).Code }()
		go func() { results <- request("PUT", child, gin.H{"expectedRevision": old, "markdown": "second"}).Code }()
		codes := map[int]int{}
		for range 2 {
			codes[<-results]++
		}
		if codes[409] != 1 || codes[200]+codes[204] != 1 {
			t.Fatalf("edit/delete results: %v", codes)
		}
		content, ok, err := s.getWorkspaceFile(t.Context(), owner, scopeTypeWorkspace, "pack", "subagents/race.md")
		if err != nil || ok != (codes[200] == 1) || ok && content != "second" {
			t.Fatalf("edit/delete winner %v, stored %q, exists %t: %v", codes, content, ok, err)
		}
	})
	t.Run("managed path and existing editable files", func(t *testing.T) {
		child := path + "/subagents/legacy-path"
		legacy := "---\ndescription: Legacy\nworkspace:\n  mode: isolated\n  path: old/place\n---\n"
		call(t, "PUT", child, gin.H{"description": "Legacy", "workspacePath": "new/place"}, 400)
		call(t, "PUT", child, gin.H{"markdown": legacy}, 400)
		// Existing files can predate the form, or originate in another runtime.
		call(t, "PUT", path+"/file", gin.H{"path": "subagents/legacy-path.md", "content": legacy}, 200)
		grant := gin.H{"expectedRevision": contentDigest(legacy), "description": "Legacy", "inlineBody": "", "tools": []string{}}
		saved := call(t, "PUT", child, grant, 200)
		if saved["workspacePath"] != "old/place" || saved["inlineBody"] != "" || saved["hasInlineBody"] != false || mustJSON(saved["tools"]) != "[]" {
			t.Fatal(saved)
		}
		raw := strings.ReplaceAll(legacy, "description: Legacy", "description: New # keep")
		saved = call(t, "PUT", child, gin.H{"expectedRevision": saved["revision"], "markdown": raw}, 200)
		call(t, "PUT", child, gin.H{"expectedRevision": saved["revision"], "markdown": strings.ReplaceAll(raw, "old/place", "new/place")}, 400)
		call(t, "PUT", child, gin.H{"expectedRevision": saved["revision"], "description": "Changed", "workspacePath": "new/place"}, 400)
		cleared := call(t, "PUT", child, gin.H{"expectedRevision": saved["revision"], "description": "Legacy fallback", "workspacePath": ""}, 200)
		if _, ok := cleared["workspacePath"]; ok || cleared["inlineBody"] != "Legacy fallback" {
			t.Fatal(cleared)
		}
	})
	t.Run("release a deleted mirror but preserve never-migrated disk files", func(t *testing.T) {
		disk := s.workspaceDiskRoot(owner, "pack")
		mirror := filepath.Join(disk, "subagents", "disk-only.md")
		if err := os.MkdirAll(filepath.Dir(mirror), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(mirror, []byte("disk original"), 0o644); err != nil {
			t.Fatal(err)
		}
		child := path + "/subagents/disk-only"
		create := gin.H{"createOnly": true, "markdown": "new"}
		call(t, "PUT", child, create, 409)
		if data, err := os.ReadFile(mirror); err != nil || string(data) != "disk original" {
			t.Fatalf("disk-only definition %q: %v", data, err)
		}
		replica := &Server{db: s.db, cfg: s.cfg}
		replica.cfg.WorkspaceRoot = t.TempDir()
		resp := send(routerFor(replica), "DELETE", path+"/file?path=subagents/disk-only.md", nil)
		if resp.Code != 204 {
			t.Fatal(resp.Body.String())
		}
		saved := call(t, "PUT", child, create, 200)
		if data, err := os.ReadFile(mirror); err != nil || string(data) != saved["markdown"] {
			t.Fatalf("recreated mirror %q: %v", data, err)
		}
	})
	t.Run("unmigrated agent child", func(t *testing.T) {
		disk, _, err := s.resolveAgentWorkspace(t.Context(), owner, "agent")
		if err != nil {
			t.Fatal(err)
		}
		dir := filepath.Join(disk, "agents", "legacy")
		if err := os.MkdirAll(dir, 0o755); err != nil {
			t.Fatal(err)
		}
		file := filepath.Join(dir, "AGENT.md")
		if err := os.WriteFile(file, []byte("original instructions"), 0o644); err != nil {
			t.Fatal(err)
		}
		call(t, "PUT", "/api/agents/agent/workspace/subagents/legacy", gin.H{"createOnly": true, "description": "Replacement"}, 409)
		reply := request("GET", "/api/agents/agent/workspace/subagents", nil)
		list, _ := parseJSONRaw(reply.Body.String()).([]any)
		if len(list) != 2 {
			t.Fatalf("expected both the migrated and the existing child: %s", reply.Body.String())
		}
		found := false
		for _, item := range list {
			child := item.(map[string]any)
			if child["name"] == "legacy" {
				found = child["inlineBody"] == "original instructions" && child["revision"] != ""
			}
		}
		if !found {
			t.Fatal("legacy child was not available for edit", list)
		}
		// A different replica can still have the old agents/<name>/AGENT.md.
		call(t, "DELETE", "/api/agents/agent/workspace/subagents/legacy", nil, 204)
		if err := os.MkdirAll(dir, 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(file, []byte("stale instructions"), 0o644); err != nil {
			t.Fatal(err)
		}
		reply = request("GET", "/api/agents/agent/workspace/subagents", nil)
		if reply.Code != 200 || strings.Contains(reply.Body.String(), "stale instructions") {
			t.Fatalf("legacy import revived a deleted child: %d %s", reply.Code, reply.Body.String())
		}
		call(t, "PUT", "/api/agents/agent/workspace/subagents/legacy", gin.H{"createOnly": true, "description": "Recreated"}, 200)
	})

}
