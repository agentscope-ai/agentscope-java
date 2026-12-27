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
	"encoding/json"
	"errors"
	"fmt"
	"mime/multipart"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
)

func TestPrivateWorkspaceNamespace(t *testing.T) {
	s := resourceTestServer(t)
	const owner = "file-owner"
	const id = "notes"
	const api = "/api/agents/notes"
	const base = api + "/workspace"
	a := &Server{db: s.db}
	a.cfg.WorkspaceRoot = t.TempDir()
	b := &Server{db: s.db}
	b.cfg.WorkspaceRoot = t.TempDir()
	resourceSQL(t, s, `INSERT INTO agents(owner_id,agent_id,name,head_version,created_at,updated_at) VALUES($1,$2,'Notes',1,1,1)`, owner, id)
	router := func(server *Server) *gin.Engine {
		r := gin.New()
		r.Use(func(c *gin.Context) { c.Set("resourceOwner", owner) })
		server.registerWorkspace(r)
		server.registerAgents(r)
		server.registerAgentExtras(r)
		return r
	}
	ra, rb := router(a), router(b)
	send := func(r *gin.Engine, method, path string, body any) *httptest.ResponseRecorder {
		q := httptest.NewRequest(method, path, strings.NewReader(mustJSON(body)))
		q.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		r.ServeHTTP(w, q)
		return w
	}
	call := func(t *testing.T, r *gin.Engine, method, path string, body any, status int) string {
		t.Helper()
		w := send(r, method, path, body)
		if w.Code != status {
			t.Fatalf("%s %s = %d, want %d: %s", method, path, w.Code, status, w.Body.String())
		}
		return w.Body.String()
	}
	put := func(t *testing.T, r *gin.Engine, path, body string) {
		t.Helper()
		call(t, r, "PUT", base+"/file?path="+path, gin.H{"content": body}, 204)
	}
	move := func(t *testing.T, r *gin.Engine, from, to string, status int) {
		t.Helper()
		call(t, r, "POST", base+"/file/move", gin.H{"from": from, "to": to}, status)
	}
	read := func(t *testing.T, r *gin.Engine, path, body string, status int) {
		t.Helper()
		got := call(t, r, "GET", base+"/file?path="+path, nil, status)
		if status == 200 && got != body {
			t.Fatalf("GET %s = %q, want %q", path, got, body)
		}
	}
	files := func(t *testing.T, version int) map[string]string {
		t.Helper()
		var response struct {
			Snapshot struct {
				Files map[string]string `json:"definitionFiles"`
			}
		}
		err := json.Unmarshal([]byte(call(t, rb, "GET", fmt.Sprintf("%s/versions/%d", api, version), nil, 200)), &response)
		if err != nil {
			t.Fatal(err)
		}
		return response.Snapshot.Files
	}
	publish := func(t *testing.T) int {
		t.Helper()
		var response struct{ Version int }
		if err := json.Unmarshal([]byte(call(t, rb, "PUT", api, gin.H{"name": "Notes"}, 200)), &response); err != nil {
			t.Fatal(err)
		}
		// Null means each replica resolves its own configured local root.
		resourceSQL(t, s, "UPDATE agents SET workspace_path=NULL WHERE owner_id=$1 AND agent_id=$2", owner, id)
		return response.Version
	}
	diskA := filepath.Join(a.cfg.WorkspaceRoot, owner, id)
	diskB := filepath.Join(b.cfg.WorkspaceRoot, owner, id)
	writeDisk := func(t *testing.T, root, path, body string) {
		t.Helper()
		p := filepath.Join(root, path)
		if err := os.MkdirAll(filepath.Dir(p), 0755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte(body), 0644); err != nil {
			t.Fatal(err)
		}
	}
	upload := func(t *testing.T, path, body string, status int) {
		t.Helper()
		var buf bytes.Buffer
		form := multipart.NewWriter(&buf)
		part, err := form.CreateFormFile("file", "sample")
		if err != nil {
			t.Fatal(err)
		}
		if _, err = part.Write([]byte(body)); err != nil {
			t.Fatal(err)
		}
		if err = form.Close(); err != nil {
			t.Fatal(err)
		}
		q := httptest.NewRequest("POST", base+"/upload?path="+path, &buf)
		q.Header.Set("Content-Type", form.FormDataContentType())
		w := httptest.NewRecorder()
		ra.ServeHTTP(w, q)
		if w.Code != status {
			t.Fatalf("upload %s = %d: %s", path, w.Code, w.Body.String())
		}
	}
	t.Run("rename overwrite publish and directory deletion across replicas", func(t *testing.T) {
		put(t, ra, "old/n.md", "source")
		put(t, ra, "other.md", "target")
		put(t, ra, "old-extra/n.md", "sibling")
		before := publish(t)
		move(t, rb, "old/n.md", "other.md", 204)
		read(t, ra, "old/n.md", "", 404)
		read(t, rb, "other.md", "source", 200)
		put(t, ra, "drafts/a.md", "a")
		put(t, ra, "drafts/sub/b.md", "b")
		put(t, ra, "drafts-archive/c.md", "c")
		writeDisk(t, diskA, "drafts/unknown.md", "stale")
		move(t, rb, "drafts", "team", 204)
		read(t, ra, "team/sub/b.md", "b", 200)
		read(t, ra, "drafts/unknown.md", "", 404)
		move(t, rb, "team", "drafts-archive", 409)
		tree := call(t, rb, "GET", base+"/files?recursive=false", nil, 200)
		if !strings.Contains(tree, `"path":"team"`) || strings.Contains(tree, "children") || strings.Contains(tree, "team/sub") {
			t.Fatal(tree)
		}
		tree = call(t, ra, "GET", base+"/files", nil, 200)
		if strings.Contains(tree, `"path":"drafts"`) || !strings.Contains(tree, `"path":"team/sub/b.md"`) {
			t.Fatal(tree)
		}
		call(t, rb, "DELETE", base+"/file?path=team", nil, 204)
		read(t, ra, "team/a.md", "", 404)
		after := files(t, publish(t))
		prior := files(t, before)
		if prior["old/n.md"] != "source" || prior["other.md"] != "target" || after["other.md"] != "source" || after["old-extra/n.md"] != "sibling" || after["drafts-archive/c.md"] != "c" {
			t.Fatal(prior, after)
		}
		for _, key := range []string{"old/n.md", "drafts/a.md", "team/a.md", "team/sub/b.md"} {
			if _, ok := after[key]; ok {
				t.Fatalf("published stale path %s", key)
			}
		}
	})
	t.Run("conditional PUT and create-only across replicas", func(t *testing.T) {
		put(t, ra, "conditional.txt", "first")
		url := base + "/file?path=conditional.txt"
		call(t, rb, "POST", url, nil, 409)
		call(t, rb, "PUT", url, gin.H{"content": "lost", "expectedRevision": "stale"}, 409)
		call(t, rb, "PUT", url+"&expectedRevision="+contentDigest("first"), gin.H{"content": "second"}, 204)
		call(t, ra, "PUT", url+"&expectedRevision="+contentDigest("first"), gin.H{"content": "lost"}, 409)
		read(t, ra, "conditional.txt", "second", 200)
	})
	t.Run("legacy text and binary and empty directory", func(t *testing.T) {
		const binary = "local\x00\xff"
		writeDisk(t, diskA, "import/n.md", "old text")
		upload(t, "import/picture.txt", binary, 204)
		if err := os.Mkdir(filepath.Join(diskA, "import", "empty"), 0755); err != nil {
			t.Fatal(err)
		}
		move(t, ra, "import", "moved", 204)
		if data, err := os.ReadFile(filepath.Join(diskA, "moved", "picture.txt")); err != nil || string(data) != binary {
			t.Fatalf("binary mirror = %q, %v", data, err)
		}
		read(t, ra, "moved/picture.txt", binary, 200)
		read(t, rb, "moved/picture.txt", "", 404)
		read(t, rb, "moved/n.md", "old text", 200)
		move(t, ra, "moved/empty", "fresh-empty", 204)
		if info, err := os.Stat(filepath.Join(diskA, "fresh-empty")); err != nil || !info.IsDir() {
			t.Fatal(info, err)
		}
		if tree := call(t, ra, "GET", base+"/files", nil, 200); !strings.Contains(tree, `"path":"fresh-empty"`) {
			t.Fatal(tree)
		}
		saved := files(t, publish(t))
		if saved["moved/n.md"] != "old text" {
			t.Fatal(saved)
		}
		if _, ok := saved["moved/picture.txt"]; ok {
			t.Fatal(saved)
		}
	})
	t.Run("binary restore identifies the disk despite matching stat values", func(t *testing.T) {
		const p = "local-restore.dat"
		put(t, ra, p, "text")
		upload(t, p, "x\x00a", 204)
		writeDisk(t, diskB, p, "x\x00b")
		info, err := os.Stat(filepath.Join(diskA, p))
		if err != nil {
			t.Fatal(err)
		}
		if err := os.Chtimes(filepath.Join(diskB, p), info.ModTime(), info.ModTime()); err != nil {
			t.Fatal(err)
		}
		read(t, ra, p, "x\x00a", 200)
		read(t, rb, p, "", 404)
		if tree := call(t, rb, "GET", base+"/files", nil, 200); strings.Contains(tree, p) {
			t.Fatal(tree)
		}
		// An exact-file deletion on another replica also supersedes an older
		// local-binary exception when a text definition has since replaced it.
		put(t, rb, p, "replacement")
		if err := b.deleteDraftFile(t.Context(), owner, scopeTypeAgent, id, p, diskB, ""); err != nil {
			t.Fatal(err)
		}
		read(t, ra, p, "", 404)
	})
	t.Run("remote directory deletion suppresses structured child import", func(t *testing.T) {
		const child = "subagents/review-old.md"
		const body = "---\ndescription: legacy\n---"
		put(t, ra, "subagents/tracked.md", body)
		writeDisk(t, diskA, child, body)
		writeDisk(t, diskA, "agents/review-alias/AGENT.md", body)
		call(t, rb, "DELETE", base+"/file?path=subagents", nil, 204)
		read(t, ra, child, "", 404)
		if got := call(t, ra, "GET", base+"/subagents", nil, 200); got != "[]" {
			t.Fatal(got)
		}
		read(t, rb, child, "", 404)
		// Recheck inside the importer too: a candidate may have been enumerated
		// before the other replica acquired the directory lock.
		_, err := a.persistSubagent(t.Context(), subagentUpsertReq{CreateOnly: true}, owner, scopeTypeAgent, id, "review-old", diskA, true)
		if !errors.Is(err, errSubagentExists) {
			t.Fatal("import after the deletion", err)
		}
		call(t, ra, "PUT", base+"/subagents/review-old", gin.H{"createOnly": true, "markdown": "new child"}, 200)
		read(t, rb, child, "new child", 200)
	})
	t.Run("move imports ordinary hidden definition files", func(t *testing.T) {
		const body = "root = true"
		writeDisk(t, diskA, "project/.editorconfig", body)
		writeDisk(t, diskA, "project/.config/editor", "nested")
		writeDisk(t, diskA, "project/.draft-staged", "temporary")
		move(t, ra, "project", "project-renamed", 204)
		read(t, ra, "project/.editorconfig", "", 404)
		read(t, rb, "project-renamed/.editorconfig", body, 200)
		read(t, rb, "project-renamed/.config/editor", "nested", 200)
		snapshot := files(t, publish(t))
		if snapshot["project-renamed/.editorconfig"] != body || snapshot["project-renamed/.draft-staged"] != "" {
			t.Fatal(snapshot)
		}
	})
	t.Run("remote descendants mask a local file but not its sibling", func(t *testing.T) {
		writeDisk(t, diskA, "project-copy", "old local file")
		writeDisk(t, diskA, "project-copy2", "local sibling")
		put(t, rb, "project-copy/notes.md", "published draft")
		read(t, ra, "project-copy", "", 404)
		read(t, ra, "project-copy/notes.md", "published draft", 200)
		read(t, ra, "project-copy2", "local sibling", 200)
	})
	t.Run("reuse masked file as a directory", func(t *testing.T) {
		put(t, ra, "brief.md", "v1")
		move(t, rb, "brief.md", "revised.md", 204)
		// Exercise restoration when the moving replica has both a stale parent
		// and real local bytes at the source.
		writeDisk(t, diskA, "revised.md", "v1")
		resourceSQL(t, s, `CREATE FUNCTION reject_reuse() RETURNS trigger LANGUAGE plpgsql AS $$
			BEGIN RAISE EXCEPTION 'forced rollback'; END $$;
			CREATE CONSTRAINT TRIGGER reject_reuse AFTER INSERT ON workspace_files
			DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.path='brief.md/current.md') EXECUTE FUNCTION reject_reuse()`)
		move(t, ra, "revised.md", "brief.md/current.md", 500)
		resourceSQL(t, s, `DROP TRIGGER reject_reuse ON workspace_files; DROP FUNCTION reject_reuse()`)
		for _, path := range []string{"brief.md", "revised.md"} {
			if data, err := os.ReadFile(filepath.Join(diskA, path)); err != nil || string(data) != "v1" {
				t.Fatalf("rollback at %s: %q %v", path, data, err)
			}
		}
		move(t, ra, "revised.md", "brief.md/current.md", 204)
		for _, r := range []*gin.Engine{ra, rb} {
			read(t, r, "brief.md/current.md", "v1", 200)
			read(t, r, "revised.md", "", 404)
		}
		writeDisk(t, diskA, "local-parent", "independent")
		move(t, ra, "brief.md/current.md", "local-parent/child", 409)
	})
	t.Run("ordinary PUT reuses a moved mirror", func(t *testing.T) {
		for _, tc := range []struct{ source, moveRoot, dest string }{
			{"brief", "brief", "brief/today.md"},
			{"old-dir/sub/note", "old-dir", "old-dir"},
		} {
			t.Run(tc.moveRoot, func(t *testing.T) {
				put(t, ra, tc.source, "original")
				archive := tc.moveRoot + "-archive"
				move(t, rb, tc.moveRoot, archive, 204)
				resourceSQL(t, s, `CREATE FUNCTION reject_plain_put() RETURNS trigger LANGUAGE plpgsql AS $$
					BEGIN RAISE EXCEPTION 'plain PUT rejected at commit'; END $$;
					CREATE CONSTRAINT TRIGGER reject_plain_put AFTER INSERT ON workspace_files
					DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_plain_put()`)
				rejected := send(ra, "PUT", base+"/file?path="+tc.dest, gin.H{"content": "new"})
				resourceSQL(t, s, `DROP TRIGGER reject_plain_put ON workspace_files; DROP FUNCTION reject_plain_put()`)
				if rejected.Code != 500 || !strings.Contains(rejected.Body.String(), "plain PUT rejected at commit") {
					t.Fatalf("expected deferred rejection, got %d: %s", rejected.Code, rejected.Body.String())
				}
				if b, err := os.ReadFile(filepath.Join(diskA, tc.source)); err != nil || string(b) != "original" {
					t.Fatalf("original mirror after rollback = %q, %v", b, err)
				}
				read(t, rb, tc.dest, "", 404)
				put(t, ra, tc.dest, "new")
				if b, err := os.ReadFile(filepath.Join(diskA, tc.dest)); err != nil || string(b) != "new" {
					t.Fatalf("new mirror = %q, %v", b, err)
				}
				for _, r := range []*gin.Engine{ra, rb} {
					read(t, r, tc.dest, "new", 200)
					read(t, r, archive+strings.TrimPrefix(tc.source, tc.moveRoot), "original", 200)
				}
			})
		}
	})
	t.Run("ordinary PUT preserves visible local content", func(t *testing.T) {
		writeDisk(t, diskA, "user-file", "local")
		writeDisk(t, diskA, "user-dir/note", "local")
		put(t, ra, "mixed/old", "tracked")
		move(t, rb, "mixed", "mixed-archive", 204)
		// A new binary on this disk is visible even beneath the old directory marker.
		upload(t, "mixed/attachment", "local\x00binary", 204)
		for path, status := range map[string]int{"user-file/child": 404, "user-dir": 500, "mixed": 500} {
			call(t, ra, "PUT", base+"/file?path="+path, gin.H{"content": "new"}, status)
			read(t, rb, path, "", 404)
		}
		read(t, ra, "user-file", "local", 200)
		read(t, ra, "user-dir/note", "local", 200)
		read(t, ra, "mixed/attachment", "local\x00binary", 200)
	})
	t.Run("absolute paths cannot reach directory traversal", func(t *testing.T) {
		move(t, ra, "//absolute", "dst", 400)
		call(t, ra, "PUT", base+"/file?path=//absolute", gin.H{"content": "x"}, 400)
	})
	t.Run("private skill deletes disk attachments on all views", func(t *testing.T) {
		path := "skills/local/assets/plot.bin"
		put(t, ra, "skills/local/SKILL.md", "main")
		upload(t, path, "plot\x00", 204)
		read(t, ra, path, "plot\x00", 200)
		call(t, rb, "DELETE", api+"/skills/workspace/local", nil, 204)
		read(t, ra, path, "", 404)
		tree := call(t, ra, "GET", base+"/files", nil, 200)
		if strings.Contains(tree, `"path":"skills/local"`) {
			t.Fatal(tree)
		}
	})
	t.Run("database rejection leaves source target and disk unchanged", func(t *testing.T) {
		put(t, ra, "reject/a", "one")
		put(t, ra, "reject/b", "two")
		put(t, ra, "upload.txt", "original")
		resourceSQL(t, s, `ALTER TABLE workspace_files ADD CONSTRAINT test_reject_path CHECK(path <> 'blocked/b' AND NOT (scope_type='agent-deleted-subagents' AND path='upload.txt'))`)
		move(t, ra, "reject", "blocked", 500)
		read(t, rb, "reject/a", "one", 200)
		read(t, rb, "blocked/a", "", 404)
		if _, err := os.Stat(filepath.Join(diskA, "blocked")); !os.IsNotExist(err) {
			t.Fatal(err)
		}
		upload(t, "upload.txt", "binary\x00", 500)
		read(t, ra, "upload.txt", "original", 200)
		if staged, err := filepath.Glob(filepath.Join(diskA, ".draft-*")); err != nil || len(staged) != 0 {
			t.Fatal(staged, err)
		}
		writeDisk(t, diskB, "blocked", "occupant")
		move(t, rb, "reject", "blocked/dir", 409)
		read(t, ra, "reject/b", "two", 200)
	})
	t.Run("known rollback restores disk and unknown commit retains recovery paths", func(t *testing.T) {
		for _, mode := range []string{"reject", "disconnect"} {
			to := "commit-" + mode
			put(t, ra, to, "previous")
			from := "incoming-" + mode
			upload(t, from, "new\x00bytes", 204)
			action := "RAISE EXCEPTION 'forced rollback'"
			if mode == "disconnect" {
				action = "PERFORM pg_terminate_backend(pg_backend_pid())"
			}
			resourceSQL(t, s, `CREATE FUNCTION reject_commit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN `+action+`; RETURN NEW; END $$;
				CREATE CONSTRAINT TRIGGER private_commit AFTER INSERT OR UPDATE ON workspace_files
				DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.path='`+to+`') EXECUTE FUNCTION reject_commit()`)
			msg := call(t, ra, "POST", base+"/file/move", gin.H{"from": from, "to": to}, 500)
			resourceSQL(t, s, `DROP TRIGGER private_commit ON workspace_files; DROP FUNCTION reject_commit()`)
			got, err := os.ReadFile(filepath.Join(diskA, to))
			if err != nil {
				t.Fatal(err)
			}
			if mode == "reject" {
				if string(got) != "previous" {
					t.Fatalf("known rollback lost destination: %q", got)
				}
				read(t, ra, from, "new\x00bytes", 200)
			} else {
				if !strings.Contains(msg, "outcome unknown") || string(got) != "new\x00bytes" {
					t.Fatalf("uncertain commit %s, disk %q", msg, got)
				}
				backup, err := filepath.Glob(filepath.Join(diskA, ".draft-*"))
				if err != nil || len(backup) != 1 {
					t.Fatal(backup, err)
				}
				old, err := os.ReadFile(backup[0])
				if err != nil || string(old) != "previous" || !strings.Contains(msg, filepath.Base(backup[0])) {
					t.Fatal(string(old), err, msg)
				}
			}
		}
	})
	waitForBlocked := func(t *testing.T, blocker uint32) uint32 {
		t.Helper()
		for deadline := time.Now().Add(5 * time.Second); time.Now().Before(deadline); {
			var pid uint32
			err := s.db.Pool.QueryRow(t.Context(), `SELECT COALESCE((SELECT pid FROM pg_stat_activity WHERE datname=current_database() AND $1=ANY(pg_blocking_pids(pid)) LIMIT 1),0)`, int32(blocker)).Scan(&pid)
			if err != nil {
				t.Fatal(err)
			}
			if pid != 0 {
				return pid
			}
			time.Sleep(5 * time.Millisecond)
		}
		t.Fatal("operation did not reach the expected lock")
		return 0
	}
	t.Run("directory move includes a concurrently committed child", func(t *testing.T) {
		put(t, ra, "race/a", "a")
		tx, err := s.db.Pool.Begin(t.Context())
		if err != nil {
			t.Fatal(err)
		}
		defer tx.Rollback(t.Context())
		if err = lockWorkspaceFilePath(t.Context(), tx, owner, scopeTypeAgent, id, "race/new"); err != nil {
			t.Fatal(err)
		}
		if err = saveDraftRow(t.Context(), tx, owner, scopeTypeAgent, id, "race/new", "new", false); err != nil {
			t.Fatal(err)
		}
		done := make(chan *httptest.ResponseRecorder, 1)
		go func() { done <- send(rb, "POST", base+"/file/move", gin.H{"from": "race", "to": "won"}) }()
		waitForBlocked(t, tx.Conn().PgConn().PID())
		if err = tx.Commit(t.Context()); err != nil {
			t.Fatal(err)
		}
		if w := <-done; w.Code != 204 {
			t.Fatal(w.Code, w.Body.String())
		}
		read(t, ra, "race/new", "", 404)
		read(t, ra, "won/new", "new", 200)
	})
	t.Run("child committed after directory deletion survives", func(t *testing.T) {
		put(t, ra, "race-delete/old", "old")
		resourceSQL(t, s, `CREATE FUNCTION pause_namespace_delete() RETURNS trigger LANGUAGE plpgsql AS $$
			BEGIN PERFORM pg_advisory_xact_lock(193736); RETURN OLD; END $$;
			CREATE TRIGGER pause_namespace_delete BEFORE DELETE ON workspace_files FOR EACH ROW
			WHEN (OLD.path='race-delete/old') EXECUTE FUNCTION pause_namespace_delete()`)
		defer resourceSQL(t, s, `DROP TRIGGER pause_namespace_delete ON workspace_files; DROP FUNCTION pause_namespace_delete()`)
		gate, err := s.db.Pool.Begin(t.Context())
		if err != nil {
			t.Fatal(err)
		}
		defer gate.Rollback(t.Context())
		if _, err = gate.Exec(t.Context(), "SELECT pg_advisory_xact_lock(193736)"); err != nil {
			t.Fatal(err)
		}
		del, write := make(chan *httptest.ResponseRecorder, 1), make(chan *httptest.ResponseRecorder, 1)
		go func() { del <- send(rb, "DELETE", base+"/file?path=race-delete", nil) }()
		ownerPID := waitForBlocked(t, gate.Conn().PgConn().PID())
		go func() { write <- send(ra, "PUT", base+"/file?path=race-delete/new", gin.H{"content": "after"}) }()
		waitForBlocked(t, ownerPID)
		if err = gate.Rollback(t.Context()); err != nil {
			t.Fatal(err)
		}
		for _, result := range []chan *httptest.ResponseRecorder{del, write} {
			if w := <-result; w.Code != 204 {
				t.Fatal(w.Code, w.Body.String())
			}
		}
		read(t, ra, "race-delete/old", "", 404)
		read(t, rb, "race-delete/new", "after", 200)
	})

}
