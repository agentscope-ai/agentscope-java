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
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
)

const (
	scopeTypeAgent     = "agent"
	scopeTypeWorkspace = "workspace"
)

// putWorkspaceFile persists text content to the shared workspace_files table and
// mirrors it onto the local workspace disk when diskRoot is non-empty.
func (s *Server) putWorkspaceFile(ctx context.Context, owner, scopeType, scopeID, relPath, content, diskRoot string) error {
	rel, err := cleanRelPath(relPath)
	if err != nil || rel == "" {
		return errPathTraversal
	}
	if diskRoot != "" {
		return s.mutateDraftFileWithHead(ctx, owner, scopeType, scopeID, rel, diskRoot, "", false, func(tx pgx.Tx, _ *string) (*string, error) {
			return &content, saveDraftRow(ctx, tx, owner, scopeType, scopeID, rel, content, false)
		})
	}
	return pgx.BeginFunc(ctx, s.db.Pool, func(tx pgx.Tx) error {
		if err := lockWorkspaceFilePath(ctx, tx, owner, scopeType, scopeID, rel); err != nil {
			return err
		}
		return saveDraftRow(ctx, tx, owner, scopeType, scopeID, rel, content, false)
	})
}

func (s *Server) getWorkspaceFile(ctx context.Context, owner, scopeType, scopeID, relPath string) (string, bool, error) {
	rel, err := cleanRelPath(relPath)
	if err != nil || rel == "" {
		return "", false, errPathTraversal
	}
	var content string
	err = s.db.Pool.QueryRow(ctx,
		`SELECT content FROM workspace_files
		 WHERE owner_id=$1 AND scope_type=$2 AND scope_id=$3 AND path=$4`,
		owner, scopeType, scopeID, rel).Scan(&content)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", false, nil
	}
	return content, err == nil, err
}

// Keep deletion history in a separate scope so neither file listings nor published
// revisions expose tombstones. Retain the historical scope name for existing data.
func deletedDraftScope(scopeType string) string {
	return scopeType + "-deleted-subagents"
}

// File APIs and the structured editor share this key, including before a row exists.
func subagentFileName(relPath string) (string, bool) {
	rel, err := cleanRelPath(relPath)
	name, prefix := strings.CutPrefix(rel, "subagents/")
	name, suffix := strings.CutSuffix(name, ".md")
	return name, err == nil && prefix && suffix && validSkillDirectory(name)
}

var errDraftMirrorType = errors.New("draft mirror is not a regular file")

// Stage beside the destination for rename. Hidden staging names are never imported.
func stageDraftMirror(full string, content *string) (string, error) {
	mode := os.FileMode(0644)
	st, err := os.Lstat(full)
	if err == nil {
		if !st.Mode().IsRegular() {
			return "", errDraftMirrorType
		}
		mode = st.Mode().Perm()
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", err
	}
	if content == nil {
		return "", nil
	}
	if err := os.MkdirAll(filepath.Dir(full), 0755); err != nil {
		return "", err
	}
	tmp := filepath.Join(filepath.Dir(full), ".draft-"+uuid.NewString())
	f, err := os.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, mode)
	if err != nil {
		return "", err
	}
	_, err = f.WriteString(*content)
	if err == nil && st != nil {
		// OpenFile applies the umask even when replacing an existing mirror.
		if info, statErr := f.Stat(); statErr != nil || info.Mode().Perm() != mode {
			err = f.Chmod(mode)
		}
	}
	if err = errors.Join(err, f.Close()); err != nil {
		_ = os.Remove(tmp)
		return "", err
	}
	return tmp, nil
}

// Find a file blocking a parent or a directory blocking the destination. A
// newly written live row cannot itself justify discarding local content.
func maskedDraftMirror(ctx context.Context, tx pgx.Tx, owner, scope, id, disk, path string) (string, error) {
	for p := path; p != "."; p = filepath.Dir(p) {
		full := filepath.Join(disk, p)
		info, err := os.Lstat(full)
		if errors.Is(err, syscall.ENOTDIR) {
			continue
		}
		if errors.Is(err, os.ErrNotExist) {
			return "", nil
		}
		if err != nil {
			return "", err
		}
		if p == path && info.Mode().IsRegular() || p != path && info.IsDir() {
			return "", nil
		}
		if p == path && !info.IsDir() || p != path && !info.Mode().IsRegular() {
			return "", errDraftMirrorType
		}
		v, err := loadWorkspaceFileView(ctx, tx, owner, scope, id, disk, p, "", false)
		if err != nil {
			return "", err
		}
		masks := workspaceFileView{markers: v.markers, diskID: v.diskID}
		err = filepath.WalkDir(full, func(entry string, d fs.DirEntry, err error) error {
			if err != nil {
				return err
			}
			rel, err := filepath.Rel(disk, entry)
			if err != nil {
				return err
			}
			// Preserve visible bytes, including marked local children of a
			// masked directory, and leave internal staging/recovery paths alone.
			if masks.diskVisible(rel) || reservedWorkspaceEntry(d.Name()) || d.Name() == ".git" {
				if p != path {
					return syscall.ENOTDIR
				}
				return errDraftMirrorType
			}
			return nil
		})
		return p, err
	}
	return "", syscall.ENOTDIR
}

// Prepare the complete replacement before moving the obsolete entry aside.
// A failed install can then restore either a directory or a file with one rename.
func replaceDraftMirror(blocker, full, staged string) error {
	if blocker != full {
		tmp, err := os.MkdirTemp(filepath.Dir(blocker), ".draft-")
		if err != nil {
			return err
		}
		defer os.RemoveAll(tmp)
		tree := filepath.Join(tmp, "new")
		rel, err := filepath.Rel(blocker, full)
		if err != nil {
			return err
		}
		leaf := filepath.Join(tree, rel)
		if err := os.MkdirAll(filepath.Dir(leaf), 0755); err != nil {
			return err
		}
		if err := os.Rename(staged, leaf); err != nil {
			return err
		}
		staged = tree
	}
	backup := filepath.Join(filepath.Dir(blocker), ".draft-"+uuid.NewString())
	if err := os.Rename(blocker, backup); err != nil {
		return err
	}
	if err := os.Rename(staged, blocker); err != nil {
		return errors.Join(err, os.Rename(backup, blocker))
	}
	return os.RemoveAll(backup)
}

type draftFileMutation func(pgx.Tx, *string) (*string, error)

func (s *Server) mutateDraftFile(ctx context.Context, owner, scopeType, scopeID, path, disk, expectedRevision string, mutate draftFileMutation) error {
	return s.mutateDraftFileWithHead(ctx, owner, scopeType, scopeID, path, disk, expectedRevision, true, mutate)
}

func (s *Server) mutateDraftFileWithHead(ctx context.Context, owner, scopeType, scopeID, path, disk, expectedRevision string, advanceHead bool, mutate draftFileMutation) error {
	locked := func(ctx context.Context, lockPath string, fn func(pgx.Tx, *string) error) error {
		return pgx.BeginFunc(ctx, s.db.Pool, func(tx pgx.Tx) error {
			if err := lockWorkspaceFilePath(ctx, tx, owner, scopeType, scopeID, lockPath); err != nil {
				return err
			}
			var live *string
			err := tx.QueryRow(ctx, `SELECT content FROM workspace_files WHERE owner_id=$1 AND scope_type=$2 AND scope_id=$3 AND path=$4 FOR UPDATE`, owner, scopeType, scopeID, path).Scan(&live)
			if err != nil && !errors.Is(err, pgx.ErrNoRows) {
				return err
			}
			return fn(tx, live)
		})
	}
	full := filepath.Join(disk, path)
	var next *string
	var staged, blocker string
	err := locked(ctx, path, func(tx pgx.Tx, current *string) error {
		if expectedRevision != "" && (current == nil || contentDigest(*current) != expectedRevision) {
			return errSubagentChanged
		}
		var err error
		next, err = mutate(tx, current)
		if err != nil {
			return err
		}
		// Stage while holding only the file lock. Slow local I/O must not hold
		// the shared workspace head row needed by unrelated draft edits.
		stageAt := full
		if next != nil {
			// A rejected transaction must not create empty parents visible in the tree.
			for parent := filepath.Dir(stageAt); parent != stageAt; parent = filepath.Dir(stageAt) {
				if _, statErr := os.Stat(parent); !errors.Is(statErr, os.ErrNotExist) {
					break
				}
				stageAt = parent
			}
		}
		staged, err = stageDraftMirror(stageAt, next)
		if next != nil && (errors.Is(err, syscall.ENOTDIR) || errors.Is(err, errDraftMirrorType)) {
			var lookupErr error
			blocker, lookupErr = maskedDraftMirror(ctx, tx, owner, scopeType, scopeID, disk, path)
			if lookupErr != nil {
				return lookupErr
			}
			if blocker != "" {
				parent := filepath.Dir(filepath.Join(disk, blocker))
				staged, err = stageDraftMirror(filepath.Join(parent, ".draft-"+uuid.NewString()), next)
			}
		}
		if err != nil {
			return err
		}
		if advanceHead && scopeType == scopeTypeWorkspace {
			return advanceWorkspaceDraftHead(ctx, tx, owner, scopeID)
		}
		return nil
	})
	if staged != "" {
		defer os.Remove(staged)
	}
	if err != nil {
		return err
	}
	// Only a confirmed commit can install a mirror. A newer writer may have
	// acquired the key between transactions, even on a different replica.
	finish, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	lockPath := path
	if blocker != "" {
		// Sibling writes may share the same obstructing parent.
		lockPath = blocker
	}
	err = locked(finish, lockPath, func(tx pgx.Tx, live *string) error {
		if (live == nil) != (next == nil) || live != nil && *live != *next {
			return nil
		}
		if next != nil {
			if blocker != "" {
				now, err := maskedDraftMirror(finish, tx, owner, scopeType, scopeID, disk, path)
				if err != nil {
					return err
				}
				if now != "" {
					if now != blocker {
						return errWorkspaceFileConflict
					}
					return replaceDraftMirror(filepath.Join(disk, blocker), full, staged)
				}
			}
			if err := os.MkdirAll(filepath.Dir(full), 0755); err != nil {
				return err
			}
			return os.Rename(staged, full)
		}
		err := os.Remove(full)
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	})
	if err != nil {
		return fmt.Errorf("draft committed; local mirror update failed: %w", err)
	}
	return nil
}

func advanceWorkspaceDraftHead(ctx context.Context, tx pgx.Tx, owner, id string) error {
	tag, err := tx.Exec(ctx, `UPDATE workspaces SET head_version=head_version+1,updated_at=$1 WHERE owner_id=$2 AND workspace_id=$3`, nowMillis(), owner, id)
	if err == nil && tag.RowsAffected() == 0 {
		return pgx.ErrNoRows
	}
	return err
}

func saveDraftRow(ctx context.Context, tx pgx.Tx, owner, scopeType, scopeID, path, content string, createOnly bool) error {
	if scopeType == scopeTypeWorkspace || scopeType == scopeTypeAgent {
		if err := checkDraftPaths(ctx, tx, owner, scopeType, scopeID, path, []string{path}); err != nil {
			return err
		}
	}
	tag, err := tx.Exec(ctx, `INSERT INTO workspace_files (owner_id,scope_type,scope_id,path,content,updated_at)
		VALUES ($1,$2,$3,$4,$5,$6) ON CONFLICT (owner_id,scope_type,scope_id,path)
		DO UPDATE SET content=EXCLUDED.content,updated_at=EXCLUDED.updated_at WHERE NOT $7::boolean`,
		owner, scopeType, scopeID, path, content, nowMillis(), createOnly)
	if err == nil && tag.RowsAffected() == 0 {
		return errSubagentExists
	}
	return err
}

func (s *Server) writeDraftFile(ctx context.Context, owner, scopeType, scopeID, rel, content, disk, expectedRevision string, createOnly bool) error {
	path, err := cleanRelPath(rel)
	if err != nil || path == "" {
		return errPathTraversal
	}
	if name, child := subagentFileName(path); child && (createOnly || expectedRevision != "") {
		// Both editing routes must respect legacy children and the same Markdown preconditions.
		_, err := s.persistSubagent(ctx, subagentUpsertReq{
			Markdown: &content, CreateOnly: createOnly, ExpectedRevision: expectedRevision,
		}, owner, scopeType, scopeID, name, disk, false)
		return err
	}
	return s.mutateDraftFile(ctx, owner, scopeType, scopeID, path, disk, expectedRevision, func(tx pgx.Tx, _ *string) (*string, error) {
		if createOnly {
			v, err := loadWorkspaceFileView(ctx, tx, owner, scopeType, scopeID, disk, path, "", false)
			if err != nil {
				return nil, err
			}
			if v.nodes[path] != nil {
				return nil, errWorkspaceFileConflict
			}
		}
		return &content, saveDraftRow(ctx, tx, owner, scopeType, scopeID, path, content, createOnly)
	})
}

func (s *Server) deleteDraftFile(ctx context.Context, owner, scopeType, scopeID, rel, disk, expectedRevision string) error {
	path, err := cleanRelPath(rel)
	if err != nil || path == "" {
		return errPathTraversal
	}
	return s.mutateDraftFile(ctx, owner, scopeType, scopeID, path, disk, expectedRevision, func(tx pgx.Tx, _ *string) (*string, error) {
		tag, err := tx.Exec(ctx, `DELETE FROM workspace_files WHERE owner_id=$1 AND scope_type=$2 AND scope_id=$3 AND path=$4`, owner, scopeType, scopeID, path)
		if _, child := subagentFileName(path); err == nil && (child || tag.RowsAffected() > 0) {
			_, err = tx.Exec(ctx, `INSERT INTO workspace_files (owner_id,scope_type,scope_id,path,updated_at)
				VALUES ($1,$2,$3,$4,$5) ON CONFLICT (owner_id,scope_type,scope_id,path)
				DO UPDATE SET content='',updated_at=EXCLUDED.updated_at`, owner, deletedDraftScope(scopeType), scopeID, path, nowMillis())
		}
		return nil, err
	})
}

func (s *Server) deleteWorkspaceFilePrefix(ctx context.Context, owner, scopeType, scopeID, prefix, diskRoot string) error {
	prefix = strings.Trim(strings.TrimSpace(prefix), "/")
	_, err := s.db.Pool.Exec(ctx,
		`DELETE FROM workspace_files
		 WHERE owner_id=$1 AND scope_type=$2 AND scope_id=$3
		   AND (path=$4 OR starts_with(path,$5))`,
		owner, scopeType, scopeID, prefix, prefix+"/")
	if err != nil {
		return err
	}
	if diskRoot != "" && prefix != "" {
		full := filepath.Join(diskRoot, filepath.FromSlash(prefix))
		_ = os.RemoveAll(full)
	}
	return nil
}

func (s *Server) listWorkspaceFilePaths(ctx context.Context, owner, scopeType, scopeID, prefix string) ([]string, error) {
	prefix = strings.Trim(strings.TrimSpace(prefix), "/")
	rows, err := s.db.Pool.Query(ctx,
		`SELECT path FROM workspace_files
		 WHERE owner_id=$1 AND scope_type=$2 AND scope_id=$3
		   AND ($4='' OR path=$4 OR starts_with(path,$5))
		 ORDER BY path`,
		owner, scopeType, scopeID, prefix, prefix+"/")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []string{}
	for rows.Next() {
		var p string
		if err := rows.Scan(&p); err != nil {
			return nil, err
		}
		out = append(out, p)
	}
	return out, rows.Err()
}

func (s *Server) listWorkspaceFileContents(ctx context.Context, owner, scopeType, scopeID, prefix string) (map[string]string, error) {
	prefix = strings.Trim(strings.TrimSpace(prefix), "/")
	rows, err := s.db.Pool.Query(ctx,
		`SELECT path, content FROM workspace_files
		 WHERE owner_id=$1 AND scope_type=$2 AND scope_id=$3
		   AND ($4='' OR path=$4 OR starts_with(path,$5))
		 ORDER BY path`,
		owner, scopeType, scopeID, prefix, prefix+"/")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := map[string]string{}
	for rows.Next() {
		var p, c string
		if err := rows.Scan(&p, &c); err != nil {
			return nil, err
		}
		out[p] = c
	}
	return out, rows.Err()
}

// resolveDefinitionScope returns the scope used for shared definition files for an agent.
// When the agent is linked to a first-class Workspace, that workspace is the truth source.
func (a agentRow) resolveDefinitionScope() (scopeType, scopeID string) {
	if a.WorkspaceID != nil && strings.TrimSpace(*a.WorkspaceID) != "" {
		return scopeTypeWorkspace, strings.TrimSpace(*a.WorkspaceID)
	}
	return scopeTypeAgent, a.AgentID
}
