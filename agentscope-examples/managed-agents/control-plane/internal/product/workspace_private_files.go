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
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

func workspaceFilePath(raw string) (string, error) {
	p, err := cleanRelPath(raw)
	if err != nil || !fs.ValidPath(p) || p == "." {
		return "", errPathTraversal
	}
	for part := range strings.SplitSeq(p, "/") {
		if reservedWorkspaceEntry(part) {
			return "", errPathTraversal
		}
	}
	return p, nil
}

func reservedWorkspaceEntry(name string) bool {
	return name == privateDiskIDFile || strings.HasPrefix(name, ".draft-")
}

func below(p, root string) bool { return p == root || strings.HasPrefix(p, root+"/") }

type workspaceFileView struct {
	nodes   map[string]*fileNode
	live    map[string]bool
	markers map[string]string
	diskID  string
}

func (v workspaceFileView) add(n *fileNode) {
	v.nodes[n.Path] = n
	for p := filepath.Dir(n.Path); p != "." && v.nodes[p] == nil; p = filepath.Dir(p) {
		v.nodes[p] = &fileNode{Name: filepath.Base(p), Path: p, Type: "dir"}
	}
}

// One ID per workspace disk, created under the scope lock only when a local
// path must be distinguished from a different replica's deleted mirror.
const privateDiskIDFile = ".managed-workspace-disk-id"

func workspaceDiskID(disk string, create bool) (string, error) {
	name := filepath.Join(disk, privateDiskIDFile)
	b, err := os.ReadFile(name)
	if errors.Is(err, os.ErrNotExist) {
		if !create {
			return "", nil
		}
		id := uuid.NewString()
		tmp, err := stageDraftMirror(name, &id)
		if err != nil {
			return "", err
		}
		defer os.Remove(tmp)
		if err = os.Link(tmp, name); errors.Is(err, os.ErrExist) {
			return workspaceDiskID(disk, false)
		}
		return id, err
	}
	if err != nil {
		return "", err
	}
	id, err := uuid.Parse(string(b))
	return id.String(), err
}

func (v workspaceFileView) diskVisible(path string) bool {
	for p := path; p != "."; p = filepath.Dir(p) {
		if v.live[p] {
			return false
		}
		if mark, ok := v.markers[p]; ok {
			return p == path && mark != "" && mark == v.diskID
		}
	}
	return true
}

// Load metadata only, including ancestors on replicas with no disk mirror.
// An empty first prefix is used for the complete listing.
func loadWorkspaceFileView(ctx context.Context, tx pgx.Tx, owner, scopeType, id, disk, from, to string, recursive bool) (workspaceFileView, error) {
	v := workspaceFileView{nodes: map[string]*fileNode{}, live: map[string]bool{}, markers: map[string]string{}}
	rows, err := tx.Query(ctx, `SELECT path,scope_type=$3,octet_length(content),CASE WHEN scope_type=$4 THEN content END
		FROM workspace_files WHERE owner_id=$1 AND scope_id=$2 AND scope_type IN ($3,$4)
		AND ($5='' OR path=$5 OR starts_with(path,$5||'/') OR starts_with($5,path||'/')
		OR ($6<>'' AND (path=$6 OR starts_with(path,$6||'/') OR starts_with($6,path||'/'))))`, owner, id, scopeType, deletedDraftScope(scopeType), from, to)
	if err != nil {
		return v, err
	}
	defer rows.Close()
	for rows.Next() {
		var path string
		var live bool
		var size int64
		var mark *string
		if err := rows.Scan(&path, &live, &size, &mark); err != nil {
			return v, err
		}
		if !fs.ValidPath(path) || path == "." {
			continue
		}
		if live {
			v.live[path] = true
			v.add(&fileNode{Name: filepath.Base(path), Path: path, Type: "file", Size: &size})
		} else {
			v.markers[path] = *mark
		}
	}
	if err := rows.Err(); err != nil {
		return v, err
	}
	v.diskID, err = workspaceDiskID(disk, false)
	if err != nil {
		return v, err
	}
	return v, v.addDisk(disk, from, to, recursive)
}

// The linked and private workspace trees share the same directory walk.
func (v workspaceFileView) addDisk(disk, from, to string, recursive bool) error {
	root, err := os.OpenRoot(disk)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	defer root.Close()
	for _, prefix := range []string{from, to} {
		if prefix == "" && from != "" {
			continue
		}
		start := prefix
		if start == "" {
			start = "."
		}
		err = fs.WalkDir(root.FS(), start, func(path string, d fs.DirEntry, err error) error {
			if errors.Is(err, os.ErrNotExist) || errors.Is(err, syscall.ENOTDIR) {
				return nil
			}
			if err != nil {
				return err
			}
			if path == "." {
				return nil
			}
			// A listing hides dot entries. A move must carry ordinary hidden
			// definition files too, including files inside hidden directories.
			if reservedWorkspaceEntry(d.Name()) || d.Name() == ".git" && d.IsDir() || prefix == "" && strings.HasPrefix(d.Name(), ".") {
				if d.IsDir() {
					return fs.SkipDir
				}
				return nil
			}
			info, err := d.Info()
			if errors.Is(err, os.ErrNotExist) {
				return nil
			}
			if err != nil {
				return err
			}
			if v.diskVisible(path) && v.nodes[path] == nil {
				n := &fileNode{Name: d.Name(), Path: path, Type: "dir"}
				if !d.IsDir() {
					size := info.Size()
					n.Type = "file"
					n.Size = &size
				}
				if d.IsDir() || info.Mode().IsRegular() {
					v.add(n)
				}
			}
			if d.IsDir() && (!recursive || v.live[path]) {
				return fs.SkipDir
			}
			return nil
		})
		if err != nil {
			return err
		}
		if to == "" || to == from {
			break
		}
	}
	return nil
}

func (v workspaceFileView) tree(recursive bool) []*fileNode {
	paths := slices.Sorted(maps.Keys(v.nodes))
	root := []*fileNode{}
	for _, p := range paths {
		if strings.HasPrefix(filepath.Base(p), ".") {
			continue
		}
		n := v.nodes[p]
		if dir := filepath.Dir(p); dir == "." {
			root = append(root, n)
		} else if recursive && v.nodes[dir] != nil {
			v.nodes[dir].Children = append(v.nodes[dir].Children, n)
		}
	}
	return root
}

// Shared with writers to other paths. A directory edit holds the exclusive
// scope key while committing its database rows and moving the local mirror.
func (s *Server) readWorkspaceScope(ctx context.Context, owner, scopeType, id string, read func(pgx.Tx) error) error {
	return pgx.BeginFunc(ctx, s.db.Pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock_shared(hashtextextended($1,0))", mustJSON([]string{owner, scopeType, id})); err != nil {
			return err
		}
		return read(tx)
	})
}

// A missing local entry cannot supply bytes even if a live descendant masks it.
func missingWorkspaceDiskFile(disk, path string) bool {
	root, err := os.OpenRoot(disk)
	if err == nil {
		defer root.Close()
		var info fs.FileInfo
		info, err = root.Stat(path)
		if err == nil && info.IsDir() {
			// A readable directory already maps to 404. Preserve other disk errors
			// until the database has had its chance to mask them.
			var dir *os.File
			dir, err = root.Open(path)
			if err == nil {
				dir.Close()
				return true
			}
		}
	}
	return errors.Is(err, os.ErrNotExist) || errors.Is(err, syscall.ENOTDIR)
}

func (s *Server) readWorkspaceFile(ctx context.Context, owner, scopeType, id, disk, path string) ([]byte, error) {
	var data []byte
	err := s.readWorkspaceScope(ctx, owner, scopeType, id, func(tx pgx.Tx) error {
		paths := []string{path}
		for i := range path {
			if path[i] == '/' {
				paths = append(paths, path[:i])
			}
		}
		var p, scope, body string
		lookup := func(checkChildren bool) error {
			return tx.QueryRow(ctx, `WITH direct AS (
				SELECT path,scope_type,CASE WHEN path=$5 THEN content ELSE '' END AS body
				FROM workspace_files WHERE owner_id=$1 AND scope_id=$2 AND scope_type IN ($3,$4) AND path=ANY($6::text[])
				ORDER BY (path=$5) DESC,(scope_type=$3) DESC LIMIT 1
			)
			SELECT path,scope_type,body FROM direct UNION ALL
			(SELECT path,scope_type,'' FROM workspace_files WHERE $7 AND NOT EXISTS (SELECT FROM direct)
			 AND owner_id=$1 AND scope_id=$2 AND scope_type=$3 AND starts_with(path,$5||'/') LIMIT 1)`,
				owner, id, scopeType, deletedDraftScope(scopeType), path, paths, checkChildren).Scan(&p, &scope, &body)
		}
		err := lookup(false)
		if errors.Is(err, pgx.ErrNoRows) {
			if missingWorkspaceDiskFile(disk, path) {
				return os.ErrNotExist
			}
			// READ COMMITTED can see a newly committed file or marker here.
			// Resolve all database candidates in this second statement's snapshot.
			err = lookup(true)
		}
		if err == nil {
			if p != path {
				return os.ErrNotExist
			}
			if scope == scopeType {
				data = []byte(body)
				return nil
			}
			id, err := workspaceDiskID(disk, false)
			if err != nil {
				return err
			}
			if body == "" || body != id {
				return os.ErrNotExist
			}
		} else if !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		root, err := os.OpenRoot(disk)
		if err != nil {
			return err
		}
		defer root.Close()
		data, err = root.ReadFile(path)
		return err
	})
	return data, err
}

// Classify without loading a binary attachment into memory. Only explicit
// writes and moves import disk text. GET, listing and publishing do not.
func privateText(f io.ReadSeeker) (string, bool, error) {
	r := bufio.NewReader(f)
	for {
		ch, n, err := r.ReadRune()
		if err == io.EOF {
			break
		}
		if err != nil {
			return "", false, err
		}
		if ch == 0 || ch == utf8.RuneError && n == 1 {
			return "", false, nil
		}
	}
	if _, err := f.Seek(0, io.SeekStart); err != nil {
		return "", false, err
	}
	data, err := io.ReadAll(f)
	return string(data), true, err
}

type workspaceFileEdit struct {
	from, to, upload, expected string
	removeSkill                bool
}

// Move/delete known database rows set-wise. Disk-only text is imported at its
// destination. The old prefix masks even children present only on other replicas.
func (e workspaceFileEdit) updateRows(ctx context.Context, tx pgx.Tx, owner, scopeType, id, disk string, v workspaceFileView) error {
	marks := map[string]string{}
	var paths, bodies []string
	if e.from != "" {
		marks[e.from] = ""
	}
	if e.removeSkill {
		// Older structured readers recognize the manifest tombstone.
		marks[e.from+"/SKILL.md"] = ""
	}
	if e.to != "" && e.from != "" {
		marks[e.to] = ""
	}
	for path, node := range v.nodes {
		if e.from == "" || !below(path, e.from) {
			continue
		}
		if _, child := subagentFileName(path); v.live[path] || child || path == e.from {
			marks[path] = ""
		}
		if e.to == "" || v.live[path] {
			continue
		}
		dest := e.to + strings.TrimPrefix(path, e.from)
		_, err := os.Lstat(filepath.Join(disk, path))
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil {
			return err
		}
		if node.Type == "file" && definitionFile(dest) {
			f, err := os.OpenInRoot(disk, path)
			if err != nil {
				return err
			}
			body, text, err := privateText(f)
			f.Close()
			if err != nil {
				return err
			}
			if text {
				paths = append(paths, dest)
				bodies = append(bodies, body)
				continue
			}
		}
		marks[dest] = "local"
	}
	// A fresh binary upload is a plain local file. Only a previous definition
	// or deletion marker requires an exception to the disk fallback.
	if e.upload != "" {
		needsMarker := v.live[e.to]
		for p := e.to; p != "."; p = filepath.Dir(p) {
			if _, ok := v.markers[p]; ok {
				needsMarker = true
				break
			}
		}
		if needsMarker {
			marks[e.to] = "local"
		}
	}
	var batch pgx.Batch
	if v.live[e.to] {
		batch.Queue(`DELETE FROM workspace_files WHERE owner_id=$1 AND scope_type=$2 AND scope_id=$3 AND path=$4`, owner, scopeType, id, e.to)
	}
	if e.from != "" {
		batch.Queue(`UPDATE workspace_files SET content='' WHERE owner_id=$1 AND scope_type=$2 AND scope_id=$3
			AND (path=$4 OR starts_with(path,$4||'/')) AND content<>''`, owner, deletedDraftScope(scopeType), id, e.from)
		batch.Queue(`WITH removed AS (
			DELETE FROM workspace_files WHERE owner_id=$1 AND scope_type=$2 AND scope_id=$3
			AND (path=$4 OR starts_with(path,$4||'/')) RETURNING path,content)
			INSERT INTO workspace_files(owner_id,scope_type,scope_id,path,content,updated_at)
			SELECT $1,$2,$3,$5||substr(path,length($4)+1),content,$6 FROM removed WHERE $5<>''`,
			owner, scopeType, id, e.from, e.to, nowMillis())
	}
	if len(paths) > 0 {
		batch.Queue(`INSERT INTO workspace_files(owner_id,scope_type,scope_id,path,content,updated_at)
			SELECT $1,$2,$3,path,body,$6 FROM unnest($4::text[],$5::text[]) f(path,body)`, owner, scopeType, id, paths, bodies, nowMillis())
	}
	paths, bodies = nil, nil
	for path, mark := range marks {
		if mark != "" {
			if v.diskID == "" {
				var err error
				v.diskID, err = workspaceDiskID(disk, true)
				if err != nil {
					return err
				}
			}
			mark = v.diskID
		}
		paths = append(paths, path)
		bodies = append(bodies, mark)
	}
	batch.Queue(`INSERT INTO workspace_files(owner_id,scope_type,scope_id,path,content,updated_at)
		SELECT $1,$2,$3,path,mark,$6 FROM unnest($4::text[],$5::text[]) f(path,mark)
		ON CONFLICT(owner_id,scope_type,scope_id,path) DO UPDATE SET content=EXCLUDED.content,updated_at=EXCLUDED.updated_at`,
		owner, deletedDraftScope(scopeType), id, paths, bodies, nowMillis())
	return tx.SendBatch(ctx, &batch).Close()
}

// Keep the same scope lock through commit and any filesystem rollback. A
// session lock is released explicitly, or by closing a disconnected backend.
func (s *Server) editWorkspaceFiles(ctx context.Context, owner, scopeType, id, disk string, e workspaceFileEdit) error {
	conn, err := s.db.Pool.Acquire(ctx)
	if err != nil {
		return err
	}
	key := mustJSON([]string{owner, scopeType, id})
	if _, err = conn.Exec(ctx, "SELECT pg_advisory_lock(hashtextextended($1,0))", key); err != nil {
		conn.Hijack().Close(context.Background())
		return err
	}
	defer func() {
		end, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if _, err := conn.Exec(end, "SELECT pg_advisory_unlock(hashtextextended($1,0))", key); err != nil {
			conn.Hijack().Close(end)
		} else {
			conn.Release()
		}
	}()
	tx, err := conn.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(context.Background())
	path := e.from
	if path == "" {
		path = e.to
	}
	v, err := loadWorkspaceFileView(ctx, tx, owner, scopeType, id, disk, path, e.to, true)
	if err != nil {
		return err
	}
	src, dst := v.nodes[e.from], v.nodes[e.to]
	if e.expected != "" {
		var body string
		err := tx.QueryRow(ctx, `SELECT content FROM workspace_files WHERE owner_id=$1 AND scope_type=$2 AND scope_id=$3 AND path=$4`, owner, scopeType, id, path).Scan(&body)
		if errors.Is(err, pgx.ErrNoRows) || err == nil && contentDigest(body) != e.expected {
			return errSubagentChanged
		}
		if err != nil {
			return err
		}
	}
	if e.from != "" && e.to != "" {
		if src == nil {
			return os.ErrNotExist
		}
		if e.from == e.to {
			return nil
		}
		if below(e.from, e.to) || below(e.to, e.from) {
			return errWorkspaceFileConflict
		}
	}
	if dst != nil && (dst.Type == "dir" || src != nil && src.Type == "dir") {
		return errWorkspaceFileConflict
	}
	for p := filepath.Dir(e.to); p != "."; p = filepath.Dir(p) {
		if n := v.nodes[p]; n != nil && n.Type == "file" {
			return errWorkspaceFileConflict
		}
	}
	if err = e.updateRows(ctx, tx, owner, scopeType, id, disk, v); err != nil {
		return err
	}
	// A single POSIX rename moves even mixed or empty directories. Temporarily
	// retain an overwritten target (or the deleted source) for a commit failure.
	old, newName := filepath.Join(disk, path), filepath.Join(disk, e.to)
	if e.upload != "" {
		old = e.upload
	}
	backupTarget := newName
	if e.to == "" {
		backupTarget = old
	}
	// A file removed on another replica may still obstruct the destination's
	// parent directory locally. Preserve that masked mirror just like an overwritten target.
	if _, err := os.Lstat(backupTarget); errors.Is(err, syscall.ENOTDIR) {
		for p := filepath.Dir(backupTarget); p != disk && p != filepath.Dir(p); p = filepath.Dir(p) {
			info, err := os.Lstat(p)
			if errors.Is(err, syscall.ENOTDIR) {
				continue
			}
			rel, relErr := filepath.Rel(disk, p)
			if err != nil || relErr != nil || !info.Mode().IsRegular() || v.diskVisible(rel) || v.live[rel] {
				return errWorkspaceFileConflict
			}
			backupTarget = p
			break
		}
	}
	backup := filepath.Join(filepath.Dir(backupTarget), ".draft-"+uuid.NewString())
	if err = os.Rename(backupTarget, backup); errors.Is(err, os.ErrNotExist) {
		backup, err = "", nil
	} else if errors.Is(err, syscall.ENOTDIR) {
		return errWorkspaceFileConflict
	} else if err != nil {
		return err
	}
	moved := false
	var missingParents []string
	if e.to != "" {
		if _, statErr := os.Lstat(old); statErr == nil {
			for p := filepath.Dir(newName); p != disk && p != "." && p != filepath.Dir(p); p = filepath.Dir(p) {
				if _, err := os.Stat(p); !errors.Is(err, os.ErrNotExist) {
					break
				}
				missingParents = append(missingParents, p)
			}
			if err = os.MkdirAll(filepath.Dir(newName), 0755); err == nil {
				err = os.Rename(old, newName)
				moved = err == nil
			}
		} else if !(errors.Is(statErr, os.ErrNotExist) || errors.Is(statErr, syscall.ENOTDIR)) || e.upload != "" {
			err = statErr
		}
	}
	if err == nil && scopeType == scopeTypeWorkspace {
		if e.removeSkill {
			err = updateWorkspaceSkillReference(ctx, tx, owner, id, filepath.Base(e.from), false)
		} else {
			err = advanceWorkspaceDraftHead(ctx, tx, owner, id)
		}
	}
	if err == nil {
		finish, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		defer cancel()
		err = tx.Commit(finish)
		if err != nil && !knownWorkspaceRollback(err) {
			// A disconnect may follow a durable commit. Keep the new path and
			// any displaced bytes until the caller verifies the database decision.
			detail := ""
			if backup != "" {
				detail = fmt.Sprintf("; previous disk entry for %q retained at %q", backupTarget, backup)
			}
			return fmt.Errorf("workspace commit outcome unknown; inspect %q and %q before retrying%s: %w", e.from, e.to, detail, err)
		}
	}
	if err != nil {
		if moved {
			err = errors.Join(err, os.Rename(newName, old))
		}
		for _, p := range missingParents {
			_ = os.Remove(p)
		}
		if backup != "" {
			err = errors.Join(err, os.Rename(backup, backupTarget))
		}
		return err
	}
	if backup != "" {
		_ = os.RemoveAll(backup)
	}
	return nil
}

func knownWorkspaceRollback(err error) bool {
	var server *pgconn.PgError
	return errors.Is(err, pgx.ErrTxCommitRollback) || pgconn.SafeToRetry(err) ||
		errors.As(err, &server) && server.Severity == "ERROR" && server.Code != "40003" && !strings.HasPrefix(server.Code, "08")
}
