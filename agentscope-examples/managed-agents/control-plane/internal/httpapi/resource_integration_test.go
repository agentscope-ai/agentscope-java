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

// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
package httpapi

import (
	"context"
	"encoding/json"
	"maps"
	"net/http/httptest"
	"os"
	"reflect"
	"slices"
	"strings"
	"testing"

	model "github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/internal/controlplane/model"
	"github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/internal/product"
	"github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/internal/store"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"golang.org/x/crypto/bcrypt"
)

func TestProductResourcePolicyAcrossHTTPAndSessionCreation(t *testing.T) {
	dsn := os.Getenv("CONTROL_PLANE_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("CONTROL_PLANE_TEST_POSTGRES_DSN not set")
	}
	cfg := product.DefaultConfig()
	cfg.DSN = dsn
	cfg.SeedUsers = false
	cfg.WorkspaceRoot = t.TempDir()
	p, err := product.Open(t.Context(), cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(p.Close)
	db, err := pgxpool.New(t.Context(), dsn)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(db.Close)
	st, err := store.Open(t.Context(), store.Config{Driver: store.DriverMemory})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	user := "resource-http-" + uuid.NewString()[:8]
	hash, _ := bcrypt.GenerateFromPassword([]byte("test-password"), bcrypt.MinCost)
	if _, err = db.Exec(t.Context(), `INSERT INTO cp.users(user_id,username,password_hash,roles_csv,created_at) VALUES($1,$1,$2,'user',0)`, user, string(hash)); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		for _, table := range []string{"account_login_sessions", "account_access_audit", "users"} {
			db.Exec(context.Background(), `DELETE FROM cp.`+table+` WHERE user_id=$1`, user)
		}
		db.Exec(context.Background(), `DELETE FROM cp.agents WHERE owner_id=$1`, user)
	})
	s := NewServer(ServerOptions{Store: st, Product: p, AuthToken: "test-service"})
	token := ""
	call := func(method, path, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		if token != "" {
			r.Header.Set("Authorization", "Bearer "+token)
		}
		out := httptest.NewRecorder()
		s.router.ServeHTTP(out, r)
		return out
	}
	response := call("POST", "/api/auth/login", `{"username":"`+user+`","password":"test-password"}`)
	var login struct {
		Token string `json:"token"`
	}
	if response.Code != 200 || json.Unmarshal(response.Body.Bytes(), &login) != nil {
		t.Fatal(response.Code, response.Body.String())
	}
	token = login.Token
	if _, err = p.EnsureManagedDefinition(t.Context(), user, "worker", product.ManagedDefinitionInput{Name: "Worker", System: "private instructions"}); err != nil {
		t.Fatal(err)
	}
	n, err := s.ensurePersonalNamespace(t.Context(), user)
	if err != nil {
		t.Fatal(err)
	}
	n.Resources = map[string]model.ResourcePolicy{"managed-agent:worker": {Mode: "restricted"}}
	if _, err = st.Access().PutNamespace(t.Context(), n, n.Version, user); err != nil {
		t.Fatal(err)
	}
	for _, request := range []struct{ method, path, body string }{{"GET", "/api/agents/worker/workspace", ""}, {"PUT", "/api/agents/worker/workspace/file?path=note.md", `{"content":"Bypass"}`}, {"POST", "/api/sessions", `{"agent":"worker"}`}} {
		response = call(request.method, request.path, request.body)
		if response.Code != 403 {
			t.Fatal("resource policy bypass", request.path, response.Code, response.Body.String())
		}
	}
	response = call("GET", "/api/v1/namespaces/"+n.Name+"/resources", "")
	if response.Code != 200 || !strings.Contains(response.Body.String(), "Worker") || strings.Contains(response.Body.String(), "private instructions") {
		t.Fatal("manager recovery catalog", response.Code, response.Body.String())
	}
	t.Run("linked agent files edit the workspace draft", func(t *testing.T) {
		request := func(method, path, body string, want int) []byte {
			t.Helper()
			r := call(method, path, body)
			if r.Code != want {
				t.Fatalf("%s %s: got %d, want %d: %s", method, path, r.Code, want, r.Body.String())
			}
			return r.Body.Bytes()
		}
		var workspace struct{ ID string }
		if err := json.Unmarshal(request("POST", "/api/workspaces", `{"name":"Bound"}`, 200), &workspace); err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			for _, table := range []string{"workspace_files", "workspace_revisions", "workspaces", "agent_versions"} {
				if _, err := db.Exec(context.Background(), "DELETE FROM cp."+table+" WHERE owner_id=$1", user); err != nil {
					t.Error(err)
				}
			}
		})
		native := "/api/workspaces/" + workspace.ID
		request("PUT", native+"/file", `{"path":"old/a.md","content":"source"}`, 200)
		request("PUT", native+"/file", `{"path":"old/only-in-workspace","content":"native"}`, 200)
		request("PUT", native+"/file", `{"path":"trash/sub/file","content":"remove"}`, 200)
		request("PUT", native+"/file", `{"path":"trash-extra/keep","content":"sibling"}`, 200)
		publish := func() product.WorkspaceRevision {
			t.Helper()
			var revision product.WorkspaceRevision
			if err := json.Unmarshal(request("POST", native+"/publish", "", 200), &revision); err != nil {
				t.Fatal(err)
			}
			return revision
		}
		before := publish()
		const agent = "linked"
		const linked = "/api/agents/" + agent + "/workspace"
		if _, err := p.EnsureManagedDefinition(t.Context(), user, agent, product.ManagedDefinitionInput{
			Name: "Linked", WorkspaceID: workspace.ID, WorkspaceBinding: &product.WorkspaceBinding{Version: before.Version},
		}); err != nil {
			t.Fatal(err)
		}
		pinned, err := p.ManagedDefinitionVersion(t.Context(), user, agent, 1)
		if err != nil {
			t.Fatal(err)
		}
		if got := string(request("GET", linked+"/file?path=old/a.md", "", 200)); got != "source" {
			t.Fatal(got)
		}
		// Give the Agent a local source and deleted directory as well. The old
		// disk-only handlers would acknowledge both operations on this replica.
		request("PUT", linked+"/file?path=old/a.md", `{"content":"source"}`, 204)
		request("PUT", linked+"/file?path=trash/sub/file", `{"content":"remove"}`, 204)
		request("POST", linked+"/file/move", `{"from":"old","to":"moved"}`, 204)
		request("DELETE", linked+"/file?path=trash", "", 204)
		request("PUT", linked+"/file?path=moved/a.md", `{"content":"lost","expectedRevision":"stale"}`, 409)
		request("POST", linked+"/file?path=empty.md", "", 204)
		request("POST", linked+"/file?path=empty.md", "", 409)
		for _, path := range []string{"old/a.md", "old/only-in-workspace", "trash/sub/file"} {
			request("GET", linked+"/file?path="+path, "", 404)
			request("GET", native+"/file?path="+path, "", 404)
		}
		var read struct{ Content string }
		if err := json.Unmarshal(request("GET", native+"/file?path=moved/a.md", "", 200), &read); err != nil || read.Content != "source" {
			t.Fatal(read, err)
		}
		tree := string(request("GET", linked+"/files", "", 200))
		if !strings.Contains(tree, `"path":"moved/only-in-workspace"`) || strings.Contains(tree, `"path":"old"`) || strings.Contains(tree, `"path":"trash"`) {
			t.Fatal(tree)
		}
		var listing struct{ Files []string }
		if err := json.Unmarshal(request("GET", native+"/files", "", 200), &listing); err != nil ||
			!slices.Equal(listing.Files, []string{"AGENTS.md", "empty.md", "moved/a.md", "moved/only-in-workspace", "trash-extra/keep"}) {
			t.Fatal(listing, err)
		}
		after := publish()
		want := maps.Clone(before.Files)
		delete(want, "old/a.md")
		delete(want, "old/only-in-workspace")
		want["moved/only-in-workspace"] = "native"
		delete(want, "trash/sub/file")
		want["moved/a.md"], want["empty.md"] = "source", ""
		if !maps.Equal(after.Files, want) || after.Version != before.Version+1 || after.DraftVersion != before.DraftVersion+5 {
			t.Fatal(before, after)
		}
		frozen, err := p.ManagedDefinitionVersion(t.Context(), user, agent, 1)
		if err != nil || !reflect.DeepEqual(frozen, pinned) {
			t.Fatal("immutable Agent version changed", err)
		}
		runtime, err := p.RuntimeDefinition(t.Context(), user, agent)
		if err != nil || runtime["workspaceVersion"] != float64(before.Version) ||
			runtime["files"].(map[string]any)["old/a.md"] != "source" {
			t.Fatal("runtime did not use pinned workspace", runtime, err)
		}

		n, err := s.ensurePersonalNamespace(t.Context(), user)
		if err != nil {
			t.Fatal(err)
		}
		n.Resources["workspace:"+workspace.ID] = model.ResourcePolicy{Mode: "restricted"}
		if _, err := st.Access().PutNamespace(t.Context(), n, n.Version, user); err != nil {
			t.Fatal(err)
		}
		request("DELETE", linked+"/file?path=moved", "", 403)
		if revision, err := p.ManagedDefinition(t.Context(), user, agent); err != nil || revision["version"] != 1 {
			t.Fatal(revision, err)
		}
		var head int
		if err := db.QueryRow(t.Context(), "SELECT head_version FROM cp.workspaces WHERE owner_id=$1 AND workspace_id=$2", user, workspace.ID).Scan(&head); err != nil || head != after.DraftVersion {
			t.Fatal(head, err)
		}
	})
}
