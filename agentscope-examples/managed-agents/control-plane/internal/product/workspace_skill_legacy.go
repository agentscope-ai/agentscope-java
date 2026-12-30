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
	"path"
	"strings"

	"github.com/jackc/pgx/v5"
)

type skillPathQuerier interface {
	Query(context.Context, string, ...any) (pgx.Rows, error)
}

// Explicit definitions and tombstones shadow a disk path and its descendants.
// A live child also makes its ancestors directories, without hiding its siblings.
type legacySkillPaths map[string]bool

func skillDraftPaths(ctx context.Context, q skillPathQuerier, owner, scope, id, dir string) (legacySkillPaths, error) {
	rows, err := q.Query(ctx, `SELECT path,scope_type=$3 FROM workspace_files
		WHERE owner_id=$1 AND scope_id=$2 AND scope_type IN ($3,$4)
		AND (path='skills' OR path=$5 OR starts_with(path,$5||'/'))`,
		owner, id, scope, deletedDraftScope(scope), dir)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	paths := legacySkillPaths{}
	for rows.Next() {
		var name string
		var live bool
		if err := rows.Scan(&name, &live); err != nil {
			return nil, err
		}
		paths[name] = true
		if live {
			for p := path.Dir(name); p != "."; p = path.Dir(p) {
				if _, seen := paths[p]; !seen {
					paths[p] = false
				}
			}
		}
	}
	return paths, rows.Err()
}

func (shadow legacySkillPaths) hidesFile(name string) bool {
	if _, found := shadow[name]; found {
		return true
	}
	for p := path.Dir(name); p != "."; p = path.Dir(p) {
		if shadow[p] {
			return true
		}
	}
	return false
}

// A private skill predating workspace_files can have its only copy on this replica.
// Import omitted text resources under the same package lock and transaction as the edit.
func importLegacySkillFiles(ctx context.Context, tx pgx.Tx, owner, scope, id, disk, name string, edits map[string]string) error {
	if scope != scopeTypeAgent {
		return nil
	}
	root, err := os.OpenRoot(disk)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	defer root.Close()
	dir := "skills/" + name
	main := dir + "/SKILL.md"
	info, err := root.Lstat(main)
	if errors.Is(err, fs.ErrNotExist) || err == nil && !info.Mode().IsRegular() {
		return nil
	}
	if err != nil {
		return err
	}

	// Database files and deletion markers take precedence over old disk contents.
	known, err := skillDraftPaths(ctx, tx, owner, scope, id, dir)
	if err != nil || known.hidesFile(main) {
		return err
	}

	// WalkDir follows its starting path. An alias of another package is not a
	// legacy copy belonging to this skill.
	for _, parent := range []string{"skills", dir} {
		info, err := root.Lstat(parent)
		if err != nil {
			return err
		}
		if !info.IsDir() {
			return fmt.Errorf("skill directory %q must be a directory, not a symbolic link", parent)
		}
	}

	var imported, bodies []string
	err = fs.WalkDir(root.FS(), dir, func(path string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if known[path] || !definitionFile(path) || strings.HasPrefix(entry.Name(), ".draft-") {
			if entry.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if _, supplied := edits[path]; supplied || known.hidesFile(path) || !entry.Type().IsRegular() || path == dir+"/"+marketplaceMetadataFile {
			return nil
		}
		clean, err := cleanRelPath(path)
		if err != nil || clean != path {
			return nil
		}
		f, err := root.Open(path)
		if err != nil {
			return err
		}
		defer f.Close()
		body, text, err := privateText(f)
		if text && err == nil {
			imported = append(imported, path)
			bodies = append(bodies, body)
		}
		return err
	})
	if err != nil || len(imported) == 0 {
		return err
	}
	if err := checkDraftPaths(ctx, tx, owner, scope, id, dir, imported); err != nil {
		return err
	}
	_, err = tx.Exec(ctx, `INSERT INTO workspace_files(owner_id,scope_type,scope_id,path,content,updated_at)
		SELECT $1,$2,$3,f.path,f.content,$6 FROM unnest($4::text[],$5::text[]) AS f(path,content)`,
		owner, scope, id, imported, bodies, nowMillis())
	return err
}
