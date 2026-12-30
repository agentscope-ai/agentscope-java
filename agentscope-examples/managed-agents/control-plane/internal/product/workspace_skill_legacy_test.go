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
	"maps"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
)

func legacySkillRouter(s *Server, owner string) *gin.Engine {
	r := gin.New()
	r.Use(func(c *gin.Context) { c.Set("resourceOwner", owner) })
	s.registerAgents(r)
	s.registerWorkspace(r)
	s.registerAgentExtras(r)
	s.registerWorkspaces(r)
	s.registerMarketplaces(r)
	return r
}

func legacySkillCall(t *testing.T, r *gin.Engine, method, path string, body any, want int) []byte {
	t.Helper()
	req := httptest.NewRequest(method, path, strings.NewReader(mustJSON(body)))
	req.Header.Set("Content-Type", "application/json")
	resp := httptest.NewRecorder()
	r.ServeHTTP(resp, req)
	if resp.Code != want {
		t.Fatalf("%s %s: got %d, want %d: %s", method, path, resp.Code, want, resp.Body.String())
	}
	return resp.Body.Bytes()
}

func writeLegacySkillFile(t *testing.T, root, name, body string) {
	t.Helper()
	path := filepath.Join(root, name)
	if err := os.MkdirAll(filepath.Dir(path), 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(body), 0644); err != nil {
		t.Fatal(err)
	}
}

func TestPrivateLegacySkillFirstEdit(t *testing.T) {
	const owner, id = "legacy-owner", "private"
	const path = "/api/agents/private/skills/workspace/report"
	const prefix = "skills/report/"
	s := resourceTestServer(t)
	s.cfg.WorkspaceRoot = t.TempDir()
	resourceSQL(t, s, "INSERT INTO agents(owner_id,agent_id,name,head_version,created_at,updated_at) VALUES ($1,$2,'Private',1,1,1)", owner, id)
	a := legacySkillRouter(s, owner)
	replica := &Server{db: s.db, cfg: s.cfg}
	replica.cfg.WorkspaceRoot = t.TempDir()
	b := legacySkillRouter(replica, owner)

	disk := filepath.Join(s.cfg.WorkspaceRoot, owner, id)
	const binary = "\x89PNG\x00\xff"
	for rel, body := range map[string]string{
		"SKILL.md": "old", "references/guide.md": "use this", ".config/options.json": "{}", "assets/chart.png": binary,
		"inputs/local.csv": "local data", ".draft-leftover": "staged", "empty.txt": "",
	} {
		writeLegacySkillFile(t, disk, prefix+rel, body)
	}

	// Reject the imported companion in PostgreSQL to exercise rollback of the first edit.
	resourceSQL(t, s, "ALTER TABLE workspace_files ADD CONSTRAINT reject_import CHECK (content <> 'use this')")
	legacySkillCall(t, a, "PUT", path, gin.H{"markdown": "updated"}, 500)
	rows, err := s.listWorkspaceFileContents(t.Context(), owner, scopeTypeAgent, id, "")
	if err != nil || len(rows) != 0 {
		t.Fatalf("rows after rejected import: %v, %v", rows, err)
	}
	if data, err := os.ReadFile(filepath.Join(disk, prefix+"SKILL.md")); err != nil || string(data) != "old" {
		t.Fatalf("main after rejected import: %q, %v", data, err)
	}
	resourceSQL(t, s, "ALTER TABLE workspace_files DROP CONSTRAINT reject_import")
	legacySkillCall(t, a, "PUT", path, gin.H{"markdown": "updated"}, 200)
	var draft skillDraftRequest
	if err := json.Unmarshal(legacySkillCall(t, b, "GET", path, nil, 200), &draft); err != nil {
		t.Fatal(err)
	}
	want := map[string]string{"references/guide.md": "use this", ".config/options.json": "{}", "empty.txt": ""}
	if draft.Markdown != "updated" || !maps.Equal(draft.Resources, want) {
		t.Fatalf("replica draft = %+v", draft)
	}

	file := "/api/agents/private/workspace/file?path=" + prefix
	if data := legacySkillCall(t, a, "GET", file+"assets/chart.png", nil, 200); string(data) != binary {
		t.Fatalf("binary changed: %x", data)
	}
	legacySkillCall(t, b, "GET", file+"assets/chart.png", nil, 404)
	if data := legacySkillCall(t, a, "GET", file+"inputs/local.csv", nil, 200); string(data) != "local data" {
		t.Fatalf("local CSV = %q", data)
	}
	legacySkillCall(t, b, "PUT", "/api/agents/private", gin.H{"name": "Private"}, 200)
	var version struct {
		Snapshot struct {
			Files map[string]string `json:"definitionFiles"`
		} `json:"snapshot"`
	}
	if err := json.Unmarshal(legacySkillCall(t, b, "GET", "/api/agents/private/versions/2", nil, 200), &version); err != nil {
		t.Fatal(err)
	}
	published := map[string]string{prefix + "SKILL.md": "updated"}
	for rel, body := range want {
		published[prefix+rel] = body
	}
	if !maps.Equal(version.Snapshot.Files, published) {
		t.Fatalf("published files = %v", version.Snapshot.Files)
	}
	t.Logf("B read %d companions and published %d files; binary read A=200 (%d bytes), B=404", len(want), len(published), len(binary))

	// B deletes the package. A still has its old disk tree when it saves a new skill.
	legacySkillCall(t, b, "DELETE", path, nil, 204)
	legacySkillCall(t, a, "PUT", path, gin.H{"markdown": "new skill"}, 200)
	var recreated skillDraftRequest
	if err := json.Unmarshal(legacySkillCall(t, b, "GET", path, nil, 200), &recreated); err != nil || recreated.Markdown != "new skill" || len(recreated.Resources) != 0 {
		t.Fatalf("recreated draft = %+v, %v", recreated, err)
	}
	rows, err = s.listWorkspaceFileContents(t.Context(), owner, scopeTypeAgent, id, "")
	if err != nil || !maps.Equal(rows, map[string]string{prefix + "SKILL.md": "new skill"}) {
		t.Fatalf("revived deleted files: %v, %v", rows, err)
	}
}

func TestPrivateSkillViewsRespectDirectoryRemoval(t *testing.T) {
	const owner, id = "skill-owner", "assistant"
	const skills = "/api/agents/assistant/skills/workspace"
	const file = "/api/agents/assistant/workspace/file?path="
	s := resourceTestServer(t)
	s.cfg.WorkspaceRoot = t.TempDir()
	replica := &Server{db: s.db, cfg: s.cfg}
	replica.cfg.WorkspaceRoot = t.TempDir()
	resourceSQL(t, s, "INSERT INTO agents(owner_id,agent_id,name,head_version,created_at,updated_at) VALUES ($1,$2,'Assistant',1,1,1)", owner, id)
	a, b := legacySkillRouter(s, owner), legacySkillRouter(replica, owner)
	disk := filepath.Join(s.cfg.WorkspaceRoot, owner, id)
	writeLegacySkillFile(t, disk, "skills/old/SKILL.md", "old")
	writeLegacySkillFile(t, disk, "skills/old-extra/SKILL.md", "keep")
	writeLegacySkillFile(t, disk, "skills/old-extra/assets/notes.md", "removed")
	legacySkillCall(t, b, "PUT", skills+"/modern", gin.H{"markdown": "modern"}, 200)
	list := func(wantOld bool, companions int) {
		t.Helper()
		var entries []struct {
			DirName       string
			ResourceCount int
		}
		if err := json.Unmarshal(legacySkillCall(t, a, "GET", skills, nil, 200), &entries); err != nil {
			t.Fatal(err)
		}
		names := map[string]bool{}
		for _, e := range entries {
			names[e.DirName] = true
			if e.DirName == "old-extra" && e.ResourceCount != companions {
				t.Fatalf("old-extra has %d visible companions, want %d", e.ResourceCount, companions)
			}
		}
		if names["old"] != wantOld || !names["old-extra"] || !names["modern"] {
			t.Fatalf("listed skills: %v", names)
		}
	}
	list(true, 1)
	legacySkillCall(t, b, "DELETE", file+"skills/old", nil, 204)
	list(false, 1)
	legacySkillCall(t, a, "GET", skills+"/old", nil, 404)
	legacySkillCall(t, a, "GET", file+"skills/old/SKILL.md", nil, 404)
	legacySkillCall(t, b, "DELETE", file+"skills/old-extra/assets", nil, 204)
	var draft skillDraftRequest
	if err := json.Unmarshal(legacySkillCall(t, a, "GET", skills+"/old-extra", nil, 200), &draft); err != nil || draft.Markdown != "keep" || len(draft.Resources) != 0 {
		t.Fatalf("remaining legacy draft: %+v, %v", draft, err)
	}
	legacySkillCall(t, b, "PUT", skills+"/old", gin.H{"markdown": "recreated"}, 200)
	list(true, 0)
	if got := string(legacySkillCall(t, a, "GET", file+"skills/old/SKILL.md", nil, 200)); got != "recreated" {
		t.Fatal(got)
	}
}

func TestMarketplaceReinstallAfterReplicaDelete(t *testing.T) {
	const owner, id = "market-owner", "work"
	s := resourceTestServer(t)
	s.cfg.WorkspaceRoot = t.TempDir()
	replica := &Server{db: s.db, cfg: s.cfg}
	replica.cfg.WorkspaceRoot = t.TempDir()
	a, b := legacySkillRouter(s, owner), legacySkillRouter(replica, owner)
	resourceSQL(t, s, "INSERT INTO workspaces(owner_id,workspace_id,name,head_version,created_at,updated_at) VALUES ($1,$2,'Work',1,1,1)", owner, id)
	var market struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(legacySkillCall(t, a, "POST", "/api/marketplaces", gin.H{"name": "Team", "type": "nacos", "config": gin.H{"skillBodies": gin.H{"reportXone": "new copy", "report_one": "another"}}}, 200), &market); err != nil {
		t.Fatal(err)
	}
	const route = "/api/workspaces/work/skills/"
	const name = "reportXone"
	const skill = route + name
	install := func(name string, want int) {
		t.Helper()
		legacySkillCall(t, a, "POST", route+"marketplace-install", gin.H{"marketplaceId": market.ID, "skillName": name}, want)
	}
	disk := s.workspaceDiskRoot(owner, id)
	legacySkillCall(t, a, "PUT", skill, gin.H{"markdown": "custom", "resources": gin.H{"old.md": "prior"}}, 200)
	// B cannot see this local-only attachment when it deletes the draft.
	writeLegacySkillFile(t, disk, "skills/"+name+"/local.dat", "\x00local")
	// The generic file view of a linked Agent uses the same workspace scope.
	resourceSQL(t, s, "INSERT INTO agents(owner_id,agent_id,name,workspace_id,workspace_path,head_version,created_at,updated_at) VALUES ($1,'linked','Linked',$2,$3,1,1,1)", owner, id, disk)
	file := "/api/agents/linked/workspace/file?path=skills/" + name + "/"
	legacySkillCall(t, a, "GET", file+"local.dat", nil, 200)
	// Replacing shared text with local bytes creates an exact disk-ID exception.
	const attachment = "replaced.dat"
	rel := "skills/" + name + "/" + attachment
	legacySkillCall(t, a, "PUT", "/api/workspaces/work/file", gin.H{"path": rel, "content": "text"}, 200)
	tmp := filepath.Join(t.TempDir(), "upload")
	if err := os.WriteFile(tmp, []byte("local\x00bytes"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.editWorkspaceFiles(t.Context(), owner, scopeTypeWorkspace, id, disk, workspaceFileEdit{to: rel, upload: tmp}); err != nil {
		t.Fatal(err)
	}
	if b := legacySkillCall(t, a, "GET", file+attachment, nil, 200); string(b) != "local\x00bytes" {
		t.Fatalf("local attachment = %q", b)
	}
	legacySkillCall(t, b, "DELETE", skill, nil, 204)
	legacySkillCall(t, a, "GET", file+"local.dat", nil, 404)
	legacySkillCall(t, a, "GET", file+attachment, nil, 404)
	legacySkillCall(t, a, "GET", skill, nil, 404)
	// Another old package exists only on A. Its name also matches a SQL LIKE pattern.
	writeLegacySkillFile(t, disk, "skills/report_one/SKILL.md", "keep me")
	install("report_one", 409)
	// A reserved runtime path makes the entire source unpublishable.
	source := marketplaceRow{MarketplaceID: market.ID, Type: "git", Name: "Team"}
	bad := map[string]string{"SKILL.md": "new copy", "examples/inputs/sample.csv": "local only"}
	if err := s.persistMarketplaceSkill(t.Context(), owner, scopeTypeWorkspace, id, disk, source, name, "v1", bad); err == nil || !strings.Contains(err.Error(), "examples/inputs/sample.csv") {
		t.Fatalf("expected the unpublishable path in the install error, got %v", err)
	}
	if rows, err := s.listWorkspaceFilePaths(t.Context(), owner, scopeTypeWorkspace, id, "skills/"+name); err != nil || len(rows) != 0 {
		t.Fatalf("unpublishable install left draft files: %v, %v", rows, err)
	}
	resourceSQL(t, s, "ALTER TABLE workspace_files ADD CONSTRAINT reject_market CHECK (content <> 'new copy')")
	install(name, 400)
	oldMain := filepath.Join(disk, "skills", name, "SKILL.md")
	if data, err := os.ReadFile(oldMain); err != nil || string(data) != "custom" {
		t.Fatalf("old mirror after failure = %q, %v", data, err)
	}
	resourceSQL(t, s, "ALTER TABLE workspace_files DROP CONSTRAINT reject_market")
	install(name, 200)
	install(name, 409)
	var draft skillDraftRequest
	if err := json.Unmarshal(legacySkillCall(t, b, "GET", skill, nil, 200), &draft); err != nil || draft.Markdown != "new copy" || len(draft.Resources) != 0 {
		t.Fatalf("reinstalled draft: %+v, %v", draft, err)
	}
	if data, err := os.ReadFile(oldMain); err != nil || string(data) != "new copy" {
		t.Fatalf("reinstalled mirror= %q, %v", data, err)
	}
	if _, err := os.Stat(filepath.Join(filepath.Dir(oldMain), "old.md")); !os.IsNotExist(err) {
		t.Fatalf("stale companion in new package: %v", err)
	}
	if data, err := os.ReadFile(filepath.Join(disk, "skills/report_one/SKILL.md")); err != nil || string(data) != "keep me" {
		t.Fatalf("unrelated legacy = %q, %v", data, err)
	}
	recovered, err := filepath.Glob(filepath.Join(disk, "skills/.removed-skill-*", name, "local.dat"))
	if err != nil || len(recovered) != 1 {
		t.Fatalf("local attachment after replacement: %v, %v", recovered, err)
	}
	if data, err := os.ReadFile(recovered[0]); err != nil || string(data) != "\x00local" {
		t.Fatalf("displaced local attachment = %q, %v", data, err)
	}
	var published WorkspaceRevision
	if err := json.Unmarshal(legacySkillCall(t, b, "POST", "/api/workspaces/work/publish", nil, 200), &published); err != nil {
		t.Fatal(err)
	}
	info := skillSourceInfo(published.Files, name)
	if len(published.Files) != 2 || info["origin"] != "marketplace" || info["modified"] != false {
		t.Fatalf("published package = %v", published.Files)
	}
	t.Log("A saw 404 after B deleted; A reinstalled (200), B published the new copy and its source; unrelated disk-only install returned 409")
}
