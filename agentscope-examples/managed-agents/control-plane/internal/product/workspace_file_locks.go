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
	"maps"
	"slices"
	"strings"

	"github.com/jackc/pgx/v5"
)

var errWorkspaceFileConflict = errors.New("workspace path conflicts with an existing file or directory")

// Serialize changes to a scope, including inserts beneath a directory being moved.
// Acquire this before any per-file advisory lock or version row lock.
func lockWorkspaceFileScope(ctx context.Context, tx pgx.Tx, owner, scopeType, scopeID string) error {
	_, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(hashtextextended($1,0))", mustJSON([]string{owner, scopeType, scopeID}))
	return err
}

func lockWorkspaceFilePath(ctx context.Context, tx pgx.Tx, owner, scopeType, scopeID, path string) error {
	scope := []string{owner, scopeType, scopeID}
	keys := []string{mustJSON(scope)}
	for i := range path {
		if path[i] == '/' {
			keys = append(keys, mustJSON(append(scope, path[:i])))
		}
	}
	keys = append(keys, mustJSON(append(scope, path)))
	// Materialize root-to-leaf order before evaluating the volatile lock calls.
	// Siblings share ancestor locks. The exclusive leaf also protects its subtree.
	_, err := tx.Exec(ctx, `WITH ordered AS MATERIALIZED (
		SELECT key, depth FROM unnest($1::text[]) WITH ORDINALITY AS keys(key, depth) ORDER BY depth
	)
	SELECT CASE WHEN depth = cardinality($1::text[]) THEN pg_advisory_xact_lock(hashtextextended(key,0))
		ELSE pg_advisory_xact_lock_shared(hashtextextended(key,0)) END FROM ordered`, keys)
	return err
}

// Check file/directory collisions against the authoritative names while the
// submitted paths (or their common subtree) are locked. No file bodies are read.
func checkDraftPaths(ctx context.Context, tx pgx.Tx, owner, scope, id, root string, paths []string) error {
	leaves := make(map[string]bool, len(paths))
	dirs := make(map[string]bool)
	for _, path := range paths {
		leaves[path] = true
		for i := strings.LastIndexByte(path, '/'); i >= 0; i = strings.LastIndexByte(path, '/') {
			path = path[:i]
			dirs[path] = true
		}
	}
	for path := range dirs {
		if leaves[path] {
			return fmt.Errorf("%w: %s", errWorkspaceFileConflict, path)
		}
	}
	rows, err := tx.Query(ctx, `SELECT path FROM workspace_files WHERE owner_id=$1 AND scope_type=$2 AND scope_id=$3
		AND (path=ANY($4) OR starts_with(path,$5))`, owner, scope, id, slices.Collect(maps.Keys(dirs)), root+"/")
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var path string
		if err := rows.Scan(&path); err != nil {
			return err
		}
		if dirs[path] {
			return fmt.Errorf("%w: %s", errWorkspaceFileConflict, path)
		}
		for i := strings.LastIndexByte(path, '/'); i >= 0; i = strings.LastIndexByte(path, '/') {
			path = path[:i]
			if leaves[path] {
				return fmt.Errorf("%w: %s", errWorkspaceFileConflict, path)
			}
		}
	}
	return rows.Err()
}
