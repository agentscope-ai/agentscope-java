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
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
)

func TestCustomSkillPublishesCompleteEdits(t *testing.T) {
	s := resourceTestServer(t)
	s.cfg.WorkspaceRoot = t.TempDir()
	const owner, id = "skill-editor", "pack"
	resourceSQL(t, s, `INSERT INTO workspaces(owner_id,workspace_id,name,head_version,created_at,updated_at) VALUES ($1,$2,'Pack',7,1,1)`, owner, id)
	router := gin.New()
	router.Use(func(c *gin.Context) { c.Set("resourceOwner", owner) })
	s.registerWorkspaces(router)
	call := func(method, path string, body any, want int) []byte {
		t.Helper()
		req := httptest.NewRequest(method, "/api/workspaces/pack/"+path, strings.NewReader(mustJSON(body)))
		req.Header.Set("Content-Type", "application/json")
		out := httptest.NewRecorder()
		router.ServeHTTP(out, req)
		if out.Code != want {
			t.Fatalf("%s %s = %d: %s", method, path, out.Code, out.Body.String())
		}
		return out.Body.Bytes()
	}
	publish := func() WorkspaceRevision {
		t.Helper()
		var r WorkspaceRevision
		if err := json.Unmarshal(call("POST", "publish", nil, 200), &r); err != nil {
			t.Fatal(err)
		}
		return r
	}
	const name = "skills/weekly"
	edit := func(body, companion string) gin.H {
		return gin.H{"markdown": body, "resources": map[string]string{"assets/intro.md": companion}}
	}
	call("PUT", name, edit("one", "companion one"), 200)
	first := publish()
	if first.DraftVersion != 8 || len(first.Files) != 2 || first.Files[name+"/SKILL.md"] != "one" || first.Files[name+"/assets/intro.md"] != "companion one" || mustJSON(first.Skills) != `[{"name":"weekly","type":"workspace"}]` {
		t.Fatal(first)
	}
	resourceSQL(t, s, `ALTER TABLE workspace_files ADD CONSTRAINT reject_companion CHECK (content <> 'reject here')`)
	call("PUT", name, edit("two", "reject here"), 500)
	call("PUT", "skills/another", edit("another", "reject here"), 500)
	call("PUT", name, gin.H{"markdown": "conflict", "resources": gin.H{"SKILL.md": "other"}}, 400)
	call("PUT", name, gin.H{"markdown": "lost asset", "resources": gin.H{"examples/inputs/sample.csv": "input"}}, 400)
	// A second replica has the same database and no local directory to flag the clash.
	firstRoot := s.cfg.WorkspaceRoot
	s.cfg.WorkspaceRoot = t.TempDir()
	call("PUT", name, gin.H{"markdown": "shadow", "resources": gin.H{"assets": "file"}}, 409)
	call("PUT", name, gin.H{"markdown": "shadow", "resources": gin.H{"assets/intro.md/nested": "file"}}, 409)
	call("PUT", "file", gin.H{"path": name + "/assets", "content": "shadow"}, 409)
	call("PUT", "file", gin.H{"path": name + "/assets/intro.md/nested", "content": "nested"}, 409)
	s.cfg.WorkspaceRoot = firstRoot
	after := publish()
	if first.Version != after.Version || first.Digest != after.Digest || first.DraftVersion != after.DraftVersion {
		t.Fatalf("failed save changed published revision: %+v", after)
	}
	w, err := s.loadWorkspace(t.Context(), owner, id)
	if err != nil || w.HeadVersion != 8 {
		t.Fatalf("failed save advanced draft: %v %v", w, err)
	}
	var read skillDraftRequest
	if err := json.Unmarshal(call("GET", name, nil, 200), &read); err != nil || read.Markdown != "one" || read.Resources["assets/intro.md"] != "companion one" {
		t.Fatalf("draft = %+v, %v", read, err)
	}
	mainPath := filepath.Join(s.workspaceDiskRoot(owner, id), name, "SKILL.md")
	if data, err := os.ReadFile(mainPath); err != nil || string(data) != "one" {
		t.Fatalf("mirror = %q, %v", data, err)
	}
	call("PUT", name, gin.H{"markdown": "two"}, 200)
	next := publish()
	if next.Version != first.Version+1 || next.DraftVersion != 9 || next.Files[name+"/SKILL.md"] != "two" || next.Files[name+"/assets/intro.md"] != "companion one" {
		t.Fatal(next)
	}
	resourceSQL(t, s, `ALTER TABLE workspaces ADD CONSTRAINT reject_skill_removal CHECK(skills_json <> '[]')`)
	call("DELETE", name, nil, 500)
	if failed := publish(); failed.Version != next.Version {
		t.Fatal(failed)
	}
	call("GET", name, nil, 200)
	resourceSQL(t, s, `ALTER TABLE workspaces DROP CONSTRAINT reject_skill_removal`)
	call("DELETE", name, nil, 204)
	call("GET", name, nil, 404)
	removed := publish()
	if removed.Version != next.Version+1 || removed.DraftVersion != 10 || len(removed.Files) != 0 || mustJSON(removed.Skills) != "[]" {
		t.Fatal(removed)
	}
	t.Run("concurrent saves preserve both workspace references", func(t *testing.T) {
		answers := make(chan error, 2)
		for _, skill := range []string{"first", "second"} {
			go func() {
				files, err := (skillDraftRequest{Markdown: skill}).files(skill)
				if err == nil {
					err = s.mutateCustomSkill(t.Context(), owner, scopeTypeWorkspace, id, s.workspaceDiskRoot(owner, id), skill, files)
				}
				answers <- err
			}()
		}
		for range 2 {
			if err := <-answers; err != nil {
				t.Fatal(err)
			}
		}
		published := publish()
		refs, ok := published.Skills.([]any)
		if !ok || len(refs) != 2 || published.DraftVersion != 12 || len(published.Files) != 2 {
			t.Fatal(published)
		}
	})
	original, err := s.workspaceRevision(t.Context(), owner, id, first.Version)
	if err != nil || original.Files[name+"/SKILL.md"] != "one" || original.Files[name+"/assets/intro.md"] != "companion one" {
		t.Fatalf("previous version = %v, %v", original, err)
	}
}
