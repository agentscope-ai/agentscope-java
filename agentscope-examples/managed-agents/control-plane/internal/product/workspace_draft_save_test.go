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
	"bytes"
	"context"
	"mime/multipart"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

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
	t.Run("an empty draft can be sent back with its version", func(t *testing.T) {
		const emptyPath = "/api/workspaces/empty/tools"
		resourceSQL(t, s, `INSERT INTO workspaces(owner_id,workspace_id,name,mcp_servers_json,head_version,created_at,updated_at)
			VALUES ($1,'empty','Empty','null',1,1,1)`, owner)
		draft := call(t, "GET", emptyPath, nil, 200)
		if mustJSON(draft["tools"]) != "[]" || mustJSON(draft["mcpServers"]) != "[]" {
			t.Fatalf("expected empty declaration lists, got %v", draft)
		}
		saved := call(t, "PUT", emptyPath, draft, 200)
		if saved["version"] != float64(2) {
			t.Fatal(saved)
		}
		call(t, "PUT", emptyPath, draft, 409)
	})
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
		notes := filepath.Join(dir, "notes.txt")
		if err := os.WriteFile(notes, []byte("user notes"), 0644); err != nil {
			t.Fatal(err)
		}
		call(t, "DELETE", "/api/agents/agent/workspace/subagents/legacy", nil, 204)
		if got, err := os.ReadFile(notes); err != nil || string(got) != "user notes" {
			t.Fatalf("legacy sidecar changed: %q, %v", got, err)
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

	for _, file := range []string{"subagents/blocked.md", "blocked.md"} {
		t.Run("raw file rolls back on disk failure/"+file, func(t *testing.T) {
			disk := filepath.Join(s.workspaceDiskRoot(owner, "pack"), file)
			if err := os.MkdirAll(disk, 0755); err != nil {
				t.Fatal(err)
			}
			head := call(t, "GET", path, nil, 200)["version"]
			call(t, "PUT", path+"/file", gin.H{"path": file, "content": "proposed"}, 500)
			call(t, "GET", path+"/file?path="+file, nil, 404)
			if after := call(t, "GET", path, nil, 200)["version"]; after != head {
				t.Fatalf("failed write advanced head to %v", after)
			}
		})
	}
	t.Run("disk delete failure preserves the live revision", func(t *testing.T) {
		const name = "busy"
		child := path + "/subagents/" + name
		saved := call(t, "PUT", child, gin.H{"markdown": "original"}, 200)
		disk := filepath.Join(s.workspaceDiskRoot(owner, "pack"), "subagents", name+".md")
		if err := os.Remove(disk); err != nil {
			t.Fatal(err)
		}
		if err := os.Mkdir(disk, 0755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(disk, "data"), []byte("keep"), 0644); err != nil {
			t.Fatal(err)
		}
		call(t, "DELETE", child+"?expectedRevision="+saved["revision"].(string), nil, 500)
		if v := call(t, "GET", path+"/file?path=subagents/busy.md", nil, 200)["content"]; v != "original" {
			t.Fatal(v)
		}
	})
	t.Run("agent file delete reaches shared definition", func(t *testing.T) {
		const base = "/api/agents/agent/workspace"
		const name = "agent-file-delete"
		saved := call(t, "PUT", base+"/subagents/"+name, gin.H{"markdown": "v1"}, 200)
		call(t, "DELETE", base+"/file?path=subagents/"+name+".md&expectedRevision=outdated", nil, 409)
		call(t, "DELETE", base+"/file?path=subagents/"+name+".md&expectedRevision="+saved["revision"].(string), nil, 204)
		disk, _, err := s.resolveAgentWorkspace(t.Context(), owner, "agent")
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(disk, "subagents", name+".md"), []byte("stale replica mirror"), 0644); err != nil {
			t.Fatal(err)
		}
		call(t, "GET", base+"/file?path=subagents/"+name+".md", nil, 404)
		if resp := request("GET", base+"/subagents", nil); resp.Code != 200 || strings.Contains(resp.Body.String(), name) {
			t.Fatalf("deleted child still listed: %s", resp.Body.String())
		}
	})
	t.Run("agent file delete removes the saved draft", func(t *testing.T) {
		const base = "/api/agents/agent/workspace/file?path=notes.txt"
		call(t, "PUT", base, gin.H{"content": "saved"}, 204)
		call(t, "DELETE", base, nil, 204)
		disk, _, err := s.resolveAgentWorkspace(t.Context(), owner, "agent")
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(disk, "notes.txt"), []byte("old mirror"), 0644); err != nil {
			t.Fatal(err)
		}
		call(t, "GET", base, nil, 404)
	})
	for _, operation := range []string{"create", "upload", "move"} {
		t.Run("restore deleted private file by "+operation, func(t *testing.T) {
			const base = "/api/agents/agent/workspace"
			path := "restored-" + operation + ".txt"
			file := base + "/file?path=" + path
			call(t, "PUT", file, gin.H{"content": "previous draft"}, 204)
			call(t, "DELETE", file, nil, 204)
			call(t, "GET", file, nil, 404)

			if operation == "create" {
				call(t, "POST", file, nil, 204)
				if read := request("GET", file, nil); read.Code != 200 || read.Body.Len() != 0 {
					t.Fatalf("read recreated file: %d %q", read.Code, read.Body.String())
				}
				return
			}

			destination := path
			if operation == "move" {
				destination = "incoming.txt"
			}
			const replacement = "new\x00bytes\r\n"
			var body bytes.Buffer
			form := multipart.NewWriter(&body)
			part, err := form.CreateFormFile("file", "notes.txt")
			if err != nil {
				t.Fatal(err)
			}
			if _, err = part.Write([]byte(replacement)); err != nil {
				t.Fatal(err)
			}
			if err = form.Close(); err != nil {
				t.Fatal(err)
			}
			req := httptest.NewRequest("POST", base+"/upload?path="+destination, &body)
			req.Header.Set("Content-Type", form.FormDataContentType())
			resp := httptest.NewRecorder()
			router.ServeHTTP(resp, req)
			if resp.Code != 204 {
				t.Fatalf("upload: %d %s", resp.Code, resp.Body.String())
			}
			if operation == "move" {
				call(t, "POST", base+"/file/move", gin.H{"from": destination, "to": path}, 204)
			}
			if read := request("GET", file, nil); read.Code != 200 || read.Body.String() != replacement {
				t.Fatalf("read after %s: %d %q", operation, read.Code, read.Body.String())
			}
		})
	}
	t.Run("canonical on disk wins over older layout at import", func(t *testing.T) {
		const base = "/api/agents/agent/workspace"
		disk, _, err := s.resolveAgentWorkspace(t.Context(), owner, "agent")
		if err != nil {
			t.Fatal(err)
		}
		dir := filepath.Join(disk, "agents", "import-both")
		if err = os.MkdirAll(dir, 0755); err != nil {
			t.Fatal(err)
		}
		if err = os.WriteFile(filepath.Join(dir, "AGENT.md"), []byte("older instructions"), 0644); err != nil {
			t.Fatal(err)
		}
		if err = os.MkdirAll(filepath.Join(disk, "subagents"), 0755); err != nil {
			t.Fatal(err)
		}
		const md = "---\ndescription: current\n---\nCurrent instructions.\n"
		if err = os.WriteFile(filepath.Join(disk, "subagents", "import-both.md"), []byte(md), 0644); err != nil {
			t.Fatal(err)
		}
		resp := request("GET", base+"/subagents", nil)
		if resp.Code != 200 {
			t.Fatal(resp.Body.String())
		}
		got := request("GET", base+"/file?path=subagents/import-both.md", nil)
		if got.Code != 200 || got.Body.String() != md {
			t.Fatalf("imported %q, want %q", got.Body.String(), md)
		}
	})
	t.Run("tools edits preserve the other half and check returned version", func(t *testing.T) {
		const name = "reports"
		servers := []gin.H{{"name": name, "url": "https://example.test/reports", "headers": gin.H{"X-Project": "testing"}}}
		v := call(t, "PUT", path+"/tools", gin.H{"mcpServers": servers, "tools": []gin.H{}}, 200)
		call(t, "PUT", path+"/tools", gin.H{"tools": []gin.H{{"type": "agent_toolset"}}}, 200)
		if got := call(t, "GET", path+"/tools", nil, 200); mustJSON(got["mcpServers"]) != mustJSON(servers) {
			t.Errorf("tools-only save dropped MCP configuration: %v", got)
		}
		call(t, "PUT", path+"/tools", gin.H{"tools": v["tools"], "mcpServers": v["mcpServers"], "version": v["version"]}, 409)
	})

	t.Run("commit failure restores the mirror", func(t *testing.T) {
		const child = path + "/subagents/rollback"
		saved := call(t, "PUT", child, gin.H{"markdown": "prior"}, 200)
		head := call(t, "GET", path, nil, 200)["version"]
		resourceSQL(t, s, `CREATE FUNCTION reject_child_commit() RETURNS trigger LANGUAGE plpgsql AS $$
			BEGIN RAISE EXCEPTION 'deferred commit rejected'; END $$;
			CREATE CONSTRAINT TRIGGER reject_child AFTER INSERT OR UPDATE OR DELETE ON workspace_files
			DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_child_commit()`)
		defer resourceSQL(t, s, `DROP TRIGGER reject_child ON workspace_files; DROP FUNCTION reject_child_commit()`)
		disk := filepath.Join(s.workspaceDiskRoot(owner, "pack"), "subagents", "rollback.md")
		for _, method := range []string{"PUT", "DELETE"} {
			call(t, method, child+"?expectedRevision="+saved["revision"].(string), gin.H{"markdown": "rejected", "expectedRevision": saved["revision"]}, 500)
			if data, err := os.ReadFile(disk); err != nil || string(data) != "prior" {
				t.Fatalf("%s failed commit left mirror %q, err %v", method, data, err)
			}
			if after := call(t, "GET", path, nil, 200)["version"]; after != head {
				t.Fatalf("head after rollback: %v", after)
			}
			if got := call(t, "GET", path+"/file?path=subagents/rollback.md", nil, 200)["content"]; got != "prior" {
				t.Fatal(got)
			}
		}
		call(t, "PUT", path+"/subagents/new-rollback", gin.H{"createOnly": true, "markdown": "new"}, 500)
		if _, err := os.Stat(filepath.Join(filepath.Dir(disk), "new-rollback.md")); !os.IsNotExist(err) {
			t.Fatalf("uncommitted child remains, err %v", err)
		}
	})

	t.Run("mirror is visible only after confirmed commit", func(t *testing.T) {
		const file = "subagents/staged.md"
		const child = path + "/subagents/staged"
		disk := filepath.Join(s.workspaceDiskRoot(owner, "pack"), file)
		resourceSQL(t, s, `CREATE FUNCTION pause_child_commit() RETURNS trigger LANGUAGE plpgsql AS $$
			BEGIN PERFORM pg_advisory_xact_lock(70311); RETURN NEW; END $$;
			CREATE CONSTRAINT TRIGGER pause_stage AFTER INSERT OR UPDATE ON workspace_files
			DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.path='subagents/staged.md') EXECUTE FUNCTION pause_child_commit()`)
		defer resourceSQL(t, s, `DROP TRIGGER pause_stage ON workspace_files; DROP FUNCTION pause_child_commit()`)
		// The gate is scoped to this test's private database. Probe only the
		// backend waiting for this transaction instead of relying on sleep timing.
		waitForWaiter := func(t *testing.T, blocker uint32) uint32 {
			t.Helper()
			for deadline := time.Now().Add(5 * time.Second); time.Now().Before(deadline); {
				var pid uint32
				err := s.db.Pool.QueryRow(t.Context(), `SELECT COALESCE((SELECT pid FROM pg_stat_activity
					WHERE datname=current_database() AND $1=ANY(pg_blocking_pids(pid)) LIMIT 1),0)`, int32(blocker)).Scan(&pid)
				if err != nil {
					t.Fatal(err)
				}
				if pid != 0 {
					return pid
				}
				time.Sleep(time.Millisecond * 5)
			}
			t.Fatal("write did not reach the expected database lock")
			return 0
		}
		t.Run("stage before waiting for the workspace head", func(t *testing.T) {
			gate, err := s.db.Pool.Begin(t.Context())
			if err != nil {
				t.Fatal(err)
			}
			defer gate.Rollback(context.Background())
			if _, err = gate.Exec(t.Context(), `SELECT 1 FROM workspaces WHERE owner_id=$1 AND workspace_id='pack' FOR UPDATE`, owner); err != nil {
				t.Fatal(err)
			}
			head := call(t, "GET", path, nil, 200)["version"]
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			done := make(chan int, 1)
			go func() {
				req := httptest.NewRequestWithContext(ctx, "PUT", path+"/subagents/ordered", strings.NewReader(`{"markdown":"staged before head"}`))
				req.Header.Set("Content-Type", "application/json")
				resp := httptest.NewRecorder()
				router.ServeHTTP(resp, req)
				done <- resp.Code
			}()
			waitForWaiter(t, gate.Conn().PgConn().PID())
			staged, err := filepath.Glob(filepath.Join(filepath.Dir(disk), ".draft-*"))
			if err != nil || len(staged) != 1 {
				t.Fatalf("writer waited for workspace head before staging: %v, %v", staged, err)
			}
			if data, err := os.ReadFile(staged[0]); err != nil || string(data) != "staged before head" {
				t.Fatalf("incomplete staging: %q, %v", data, err)
			}
			cancel()
			if status := <-done; status != 500 {
				t.Fatalf("canceled write returned %d", status)
			}
			if _, err = os.Stat(staged[0]); !os.IsNotExist(err) {
				t.Fatalf("canceled stage remains: %v", err)
			}
			call(t, "GET", path+"/file?path=subagents/ordered.md", nil, 404)
			if got := call(t, "GET", path, nil, 200)["version"]; got != head {
				t.Fatalf("head advanced on cancellation: %v", got)
			}
		})
		for _, scenario := range []string{"concurrent", "cancel", "missing-stage"} {
			t.Run(scenario, func(t *testing.T) {
				call(t, "DELETE", child, nil, 204)
				gate, err := s.db.Pool.Begin(t.Context())
				if err != nil {
					t.Fatal(err)
				}
				defer gate.Rollback(context.Background())
				if _, err := gate.Exec(t.Context(), "SELECT pg_advisory_xact_lock(70311)"); err != nil {
					t.Fatal(err)
				}
				reqCtx, cancel := context.WithCancel(t.Context())
				defer cancel()
				out := make(chan *httptest.ResponseRecorder, 1)
				go func() {
					req := httptest.NewRequestWithContext(reqCtx, "PUT", child, strings.NewReader(`{"markdown":"first"}`))
					req.Header.Set("Content-Type", "application/json")
					resp := httptest.NewRecorder()
					router.ServeHTTP(resp, req)
					out <- resp
				}()
				writer := waitForWaiter(t, gate.Conn().PgConn().PID())
				if _, err := os.Stat(disk); !os.IsNotExist(err) {
					t.Fatalf("canonical file visible before commit: %v", err)
				}
				call(t, "GET", path+"/file?path="+file, nil, 404)
				other := make(chan *httptest.ResponseRecorder, 1)
				switch scenario {
				case "concurrent":
					replica := &Server{db: s.db, cfg: s.cfg}
					r := routerFor(replica)
					go func() { other <- send(r, "PUT", child, gin.H{"markdown": "second"}) }()
					waitForWaiter(t, writer)
				case "cancel":
					cancel()
					if resp := <-out; resp.Code != 500 {
						t.Fatalf("uncertain commit returned %d", resp.Code)
					}
				case "missing-stage":
					tmp, err := filepath.Glob(filepath.Join(filepath.Dir(disk), ".draft-*"))
					if err != nil || len(tmp) != 1 {
						t.Fatalf("staged files: %v, %v", tmp, err)
					}
					if err = os.Remove(tmp[0]); err != nil {
						t.Fatal(err)
					}
				}
				if err := gate.Rollback(t.Context()); err != nil {
					t.Fatal(err)
				}
				switch scenario {
				case "cancel":
					// The server may have committed despite the disconnected client.
					// Wait for that transaction to end before inspecting its decision.
					resourceSQL(t, s, `SELECT pg_advisory_xact_lock(hashtextextended($1,0))`, mustJSON([]string{owner, scopeTypeWorkspace, "pack", file}))
					if _, err := os.Stat(disk); !os.IsNotExist(err) {
						t.Fatalf("uncertain commit installed a mirror: %v", err)
					}
					dbValue, live, err := s.getWorkspaceFile(t.Context(), owner, scopeTypeWorkspace, "pack", file)
					if err != nil {
						t.Fatal(err)
					}
					if live {
						if got := call(t, "GET", path+"/file?path="+file, nil, 200)["content"]; got != dbValue {
							t.Fatal(got)
						}
					} else {
						call(t, "GET", path+"/file?path="+file, nil, 404)
					}
				case "missing-stage":
					resp := <-out
					if resp.Code != 500 || !strings.Contains(resp.Body.String(), "draft committed") {
						t.Fatalf("post-commit mirror failure: %d %s", resp.Code, resp.Body.String())
					}
					if got := call(t, "GET", path+"/file?path="+file, nil, 200)["content"]; got != "first" {
						t.Fatal(got)
					}
				case "concurrent":
					first, second := <-out, <-other
					if first.Code != 200 || second.Code != 200 {
						t.Fatalf("writers returned %d,%d", first.Code, second.Code)
					}
					if data, err := os.ReadFile(disk); err != nil || string(data) != "second" {
						t.Fatalf("stale mirror %q, %v", data, err)
					}
					if got := call(t, "GET", path+"/file?path="+file, nil, 200)["content"]; got != "second" {
						t.Fatal(got)
					}
				}
			})
		}
	})

	t.Run("raw files preserve the opened revision", func(t *testing.T) {
		for _, file := range []string{"notes/plan.md", "subagents/raw-condition.md"} {
			endpoint := path + "/file"
			read := endpoint + "?path=" + file
			original := "first\r\n正文  \n"
			created := call(t, "PUT", endpoint, gin.H{"path": file, "content": original, "createOnly": true}, 200)
			revision := contentDigest(original)
			if created["revision"] != revision || call(t, "GET", read, nil, 200)["revision"] != revision {
				t.Fatal("missing revision for", file)
			}
			call(t, "PUT", endpoint, gin.H{"path": file, "content": "", "createOnly": true}, 409)
			updated := call(t, "PUT", endpoint, gin.H{"path": file, "content": "", "expectedRevision": revision}, 200)
			if updated["revision"] != contentDigest("") {
				t.Fatal(updated)
			}
			call(t, "PUT", endpoint, gin.H{"path": file, "content": "stale", "expectedRevision": revision}, 409)
			call(t, "DELETE", read+"&expectedRevision="+revision, nil, 409)
			for _, invalid := range []any{"", nil, true} {
				call(t, "PUT", endpoint, gin.H{"path": file, "content": "invalid", "expectedRevision": invalid}, 400)
			}
			call(t, "PUT", endpoint, gin.H{"path": file, "content": "invalid", "createOnly": true, "expectedRevision": updated["revision"]}, 400)
			if got := call(t, "GET", read, nil, 200); got["content"] != "" || got["revision"] != updated["revision"] {
				t.Fatal(got)
			}
			legacy := call(t, "PUT", endpoint, gin.H{"path": file, "content": "legacy"}, 200)
			if len(legacy) != 1 || legacy["path"] != file {
				t.Fatal(legacy)
			}
			call(t, "DELETE", read+"&expectedRevision="+contentDigest("legacy"), nil, 204)
			call(t, "PUT", endpoint, gin.H{"path": file, "content": "late", "expectedRevision": contentDigest("legacy")}, 409)
			call(t, "GET", read, nil, 404)
		}
	})
}

func TestStageDraftMirrorPreservesFileMode(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("POSIX group permissions")
	}
	// A shared workspace may make files group-writable after creation.
	full := filepath.Join(t.TempDir(), "report.md")
	if err := os.WriteFile(full, []byte("original"), 0o644); err != nil {
		t.Fatal(err)
	}
	const mode = 0o664
	if err := os.Chmod(full, mode); err != nil {
		t.Fatal(err)
	}

	content := "updated"
	staged, err := stageDraftMirror(full, &content)
	if err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(staged)
	if err != nil {
		t.Fatal(err)
	}
	if got := info.Mode().Perm(); got != mode {
		t.Fatalf("replacement mode = %04o, want %04o", got, mode)
	}
}

func TestStageDraftMirrorRejectsSymlink(t *testing.T) {
	dir := t.TempDir()
	target := filepath.Join(dir, "report.md")
	if err := os.WriteFile(target, []byte("original"), 0o644); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(dir, "link.md")
	if err := os.Symlink(target, link); err != nil {
		if runtime.GOOS == "windows" {
			t.Skipf("cannot create test symlink: %v", err)
		}
		t.Fatal(err)
	}
	content := "updated"
	if _, err := stageDraftMirror(link, &content); err == nil {
		t.Fatal("expected staging to reject a symbolic link")
	}
}
