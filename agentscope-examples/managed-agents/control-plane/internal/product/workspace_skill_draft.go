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
	"context"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/jackc/pgx/v5"
)

type skillDraftRequest struct {
	Markdown  string            `json:"markdown"`
	Resources map[string]string `json:"resources"`
}

// Files not supplied by an edit (including marketplace provenance) keep their content.
func (r skillDraftRequest) files(name string) (map[string]string, error) {
	prefix := "skills/" + name + "/"
	if !definitionFile(prefix + "SKILL.md") {
		return nil, fmt.Errorf("skill %q is outside the publishable definition", name)
	}
	files := map[string]string{prefix + "SKILL.md": r.Markdown}
	for key, content := range r.Resources {
		rel, err := cleanRelPath(key)
		path := prefix + rel
		_, duplicate := files[path]
		if err != nil || rel == "" || rel == marketplaceMetadataFile || duplicate || !definitionFile(path) {
			return nil, fmt.Errorf("invalid or repeated skill resource %q", key)
		}
		files[path] = content
	}
	return files, nil
}

func (s *Server) editCustomSkill(c *gin.Context, owner, scope, id, disk string) bool {
	name := c.Param("name")
	if !validSkillDirectory(name) {
		writeErr(c, http.StatusBadRequest, "invalid name")
		return false
	}
	var files map[string]string
	if c.Request.Method == http.MethodPut {
		var req skillDraftRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			writeErr(c, http.StatusBadRequest, "invalid body")
			return false
		}
		var err error
		if files, err = req.files(name); err != nil {
			writeErr(c, http.StatusBadRequest, err.Error())
			return false
		}
	}
	if files == nil {
		if err := s.editWorkspaceFiles(c.Request.Context(), owner, scope, id, disk, workspaceFileEdit{from: "skills/" + name, removeSkill: true}); err != nil {
			workspaceFileError(c, err)
			return false
		}
		return true
	}
	if err := s.mutateCustomSkill(c.Request.Context(), owner, scope, id, disk, name, files); err != nil {
		status := http.StatusInternalServerError
		if errors.Is(err, errWorkspaceFileConflict) {
			status = http.StatusConflict
		} else if errors.Is(err, pgx.ErrNoRows) {
			status = http.StatusNotFound
		}
		writeErr(c, status, err.Error())
		return false
	}
	return true
}

// The file set, the workspace reference and its draft version are one publication input.
// The local files are mirrors. Install them only after the database confirms the commit.
func (s *Server) mutateCustomSkill(ctx context.Context, owner, scope, id, disk, name string, files map[string]string) error {
	paths := make([]string, 0, len(files))
	bodies := make([]string, 0, len(files))
	for path, body := range files {
		paths = append(paths, path)
		bodies = append(bodies, body)
	}
	staged := make(map[string]string, len(files))
	defer func() {
		for _, tmp := range staged {
			os.Remove(tmp)
		}
	}()
	locked := func(ctx context.Context, apply func(pgx.Tx) error) error {
		return pgx.BeginFunc(ctx, s.db.Pool, func(tx pgx.Tx) error {
			if err := lockWorkspaceFilePath(ctx, tx, owner, scope, id, "skills/"+name); err != nil {
				return err
			}
			return apply(tx)
		})
	}
	err := locked(ctx, func(tx pgx.Tx) error {
		if err := importLegacySkillFiles(ctx, tx, owner, scope, id, disk, name, files); err != nil {
			return err
		}
		if err := checkDraftPaths(ctx, tx, owner, scope, id, "skills/"+name, paths); err != nil {
			return err
		}
		_, err := tx.Exec(ctx, `INSERT INTO workspace_files(owner_id,scope_type,scope_id,path,content,updated_at)
			SELECT $1,$2,$3,f.path,f.content,$6 FROM unnest($4::text[],$5::text[]) AS f(path,content)
			ON CONFLICT (owner_id,scope_type,scope_id,path)
			DO UPDATE SET content=EXCLUDED.content,updated_at=EXCLUDED.updated_at`, owner, scope, id, paths, bodies, nowMillis())
		if err != nil {
			return err
		}
		for path, content := range files {
			tmp, err := stageDraftMirror(filepath.Join(disk, path), &content)
			if err != nil {
				return err
			}
			staged[path] = tmp
		}
		if scope == scopeTypeAgent {
			// A private file edit does not publish a new Agent version or enable a skill.
			return nil
		}
		return updateWorkspaceSkillReference(ctx, tx, owner, id, name, true)
	})
	if err != nil {
		return err
	}

	finish, cancel := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
	defer cancel()
	err = locked(finish, func(tx pgx.Tx) error {
		// A concurrent writer can commit between the two transactions.
		rows, err := tx.Query(finish, `SELECT path,content FROM workspace_files WHERE
			owner_id=$1 AND scope_type=$2 AND scope_id=$3 AND path=ANY($4)`, owner, scope, id, paths)
		if err != nil {
			return err
		}
		defer rows.Close()
		for rows.Next() {
			var path, live string
			if err := rows.Scan(&path, &live); err != nil {
				return err
			}
			if live == files[path] {
				if err := os.Rename(staged[path], filepath.Join(disk, path)); err != nil {
					return err
				}
			}
		}
		return rows.Err()
	})
	if err != nil {
		return fmt.Errorf("skill draft committed; local mirror update failed: %w", err)
	}
	return nil
}

// Commit the reference and head with the files that the next publication will use.
func updateWorkspaceSkillReference(ctx context.Context, tx pgx.Tx, owner, id, name string, include bool) error {
	var previous *string
	if err := tx.QueryRow(ctx, `SELECT skills_json FROM workspaces WHERE owner_id=$1 AND workspace_id=$2 FOR UPDATE`, owner, id).Scan(&previous); err != nil {
		return err
	}
	refs := parseJSONArray(deref(previous))
	next := make([]any, 0, len(refs)+1)
	found := false
	for _, ref := range refs {
		m, _ := ref.(map[string]any)
		if m["name"] == name || m["id"] == name {
			found = true
			if !include {
				continue
			}
		}
		next = append(next, ref)
	}
	if include && !found {
		next = append(next, gin.H{"type": "workspace", "name": name})
	}
	_, err := tx.Exec(ctx, `UPDATE workspaces SET skills_json=$1,head_version=head_version+1,updated_at=$2
		WHERE owner_id=$3 AND workspace_id=$4`, mustJSON(next), nowMillis(), owner, id)
	return err
}

// Read the main file and its companions in the same SQL snapshot.
func (s *Server) skillDraftContent(ctx context.Context, owner, scope, id, name string) (string, map[string]string, bool, error) {
	prefix := "skills/" + name + "/"
	files, err := s.listWorkspaceFileContents(ctx, owner, scope, id, strings.TrimSuffix(prefix, "/"))
	if err != nil {
		return "", nil, false, err
	}
	md, ok := files[prefix+"SKILL.md"]
	resources := make(map[string]string)
	for path, body := range files {
		if rel, under := strings.CutPrefix(path, prefix); under && rel != "SKILL.md" && rel != marketplaceMetadataFile {
			resources[rel] = body
		}
	}
	return md, resources, ok, nil
}
