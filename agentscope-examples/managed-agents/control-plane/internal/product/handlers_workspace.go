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
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"syscall"

	"github.com/gin-gonic/gin"
	"github.com/jackc/pgx/v5"
)

func (s *Server) registerWorkspace(r gin.IRouter) {
	base := "/api/agents/:id/workspace"
	r.GET(base, s.workspaceSummary)
	r.GET(base+"/files", s.workspaceFiles)
	r.GET(base+"/file", s.workspaceReadFile)
	r.PUT(base+"/file", s.workspaceWriteFile)
	r.POST(base+"/file", s.workspaceCreateFile)
	r.POST(base+"/file/move", s.workspaceMoveFile)
	r.DELETE(base+"/file", s.workspaceDeleteFile)
	r.POST(base+"/upload", s.workspaceUpload)
	r.GET(base+"/subagents", s.listSubagents)
	r.PUT(base+"/subagents/:name", s.upsertSubagent)
	r.POST(base+"/subagents/from-agent", s.subagentFromAgent)
	r.DELETE(base+"/subagents/:name", s.deleteSubagent)
}

func (s *Server) resolveAgentWorkspace(ctx context.Context, owner, agentID string) (string, agentRow, error) {
	a, err := s.loadAgent(ctx, owner, agentID)
	if err != nil {
		return "", a, err
	}
	ws := s.agentWorkspacePath(a)
	_ = os.MkdirAll(ws, 0o755)
	return ws, a, nil
}

func (s *Server) agentWorkspacePath(a agentRow) string {
	if ws := strings.TrimSpace(deref(a.WorkspacePath)); ws != "" {
		return ws
	}
	return filepath.Join(s.cfg.WorkspaceRoot, a.OwnerID, a.AgentID)
}

// SetLinkedWorkspaceAccess supplies the native workspace permission for an Agent file request.
func SetLinkedWorkspaceAccess(c *gin.Context, allowed func(string) bool) {
	c.Set("linkedWorkspaceAccess", allowed)
}

func (s *Server) resolveAgentFileWorkspace(c *gin.Context) (string, agentRow, bool) {
	a, err := s.loadAgent(c.Request.Context(), currentResourceOwner(c), c.Param("id"))
	if err != nil {
		writeErr(c, http.StatusNotFound, "agent not found")
		return "", a, false
	}
	if scope, id := a.resolveDefinitionScope(); scope == scopeTypeWorkspace {
		if check, ok := c.Get("linkedWorkspaceAccess"); ok && !check.(func(string) bool)(id) {
			writeErr(c, http.StatusForbidden, "workspace access required")
			return "", a, false
		}
	}
	ws := s.agentWorkspacePath(a)
	if c.Request.Method != http.MethodGet {
		if err := os.MkdirAll(ws, 0755); err != nil {
			workspaceFileError(c, err)
			return "", a, false
		}
	}
	return ws, a, true
}

func cleanRelPath(p string) (string, error) {
	p = strings.TrimSpace(p)
	p = strings.TrimPrefix(p, "/")
	p = filepath.Clean(p)
	if !filepath.IsLocal(p) {
		return "", errPathTraversal
	}
	p = filepath.ToSlash(p)
	if p == "." {
		p = ""
	}
	if strings.HasPrefix(p, "../") || p == ".." || strings.Contains(p, "/../") {
		return "", errPathTraversal
	}
	if strings.Contains(p, "..") {
		return "", errPathTraversal
	}
	return p, nil
}

var errPathTraversal = &pathError{msg: "invalid path"}

type pathError struct{ msg string }

func (e *pathError) Error() string { return e.msg }

func joinWorkspace(root, rel string) (string, error) {
	rel, err := cleanRelPath(rel)
	if err != nil {
		return "", err
	}
	full := filepath.Join(root, filepath.FromSlash(rel))
	absRoot, err := filepath.Abs(root)
	if err != nil {
		return "", err
	}
	absFull, err := filepath.Abs(full)
	if err != nil {
		return "", err
	}
	if absFull != absRoot && !strings.HasPrefix(absFull, absRoot+string(os.PathSeparator)) {
		return "", errPathTraversal
	}
	return absFull, nil
}

func (s *Server) workspaceSummary(c *gin.Context) {
	owner := currentResourceOwner(c)
	ws, _, err := s.resolveAgentWorkspace(c.Request.Context(), owner, c.Param("id"))
	if err != nil {
		writeErr(c, http.StatusNotFound, "agent not found")
		return
	}
	info, err := os.Stat(ws)
	exists := err == nil && info.IsDir()
	agentsMd := fileExists(filepath.Join(ws, "AGENTS.md"))
	memoryMd := fileExists(filepath.Join(ws, "MEMORY.md"))
	skillCount := countDirs(filepath.Join(ws, "skills"))
	subagentCount := countFilesWithExt(filepath.Join(ws, "subagents"), ".md")
	if subagentCount == 0 {
		// Legacy layout fallback.
		subagentCount = countDirs(filepath.Join(ws, "agents"))
	}
	dailyMemoryCount := countFilesWithExt(filepath.Join(ws, "memory"), ".md")
	a, _ := s.loadAgent(c.Request.Context(), owner, c.Param("id"))
	wsID := ""
	if a.WorkspaceID != nil {
		wsID = *a.WorkspaceID
	}
	if wsID != "" {
		if content, ok, _ := s.getWorkspaceFile(c.Request.Context(), owner, scopeTypeWorkspace, wsID, "AGENTS.md"); ok && content != "" {
			agentsMd = true
		}
		if paths, err := s.listWorkspaceFilePaths(c.Request.Context(), owner, scopeTypeWorkspace, wsID, "skills"); err == nil {
			n := 0
			for _, p := range paths {
				if strings.HasSuffix(p, "/SKILL.md") {
					n++
				}
			}
			skillCount = n
		}
		if paths, err := s.listWorkspaceFilePaths(c.Request.Context(), owner, scopeTypeWorkspace, wsID, "subagents"); err == nil {
			n := 0
			for _, p := range paths {
				if strings.HasSuffix(p, ".md") {
					n++
				}
			}
			subagentCount = n
		}
	}
	c.JSON(http.StatusOK, gin.H{
		"agentId":          c.Param("id"),
		"workspacePath":    ws,
		"workspaceId":      nullStr(wsID),
		"exists":           exists,
		"agentsMdExists":   agentsMd,
		"memoryMdExists":   memoryMd,
		"skillCount":       skillCount,
		"subagentCount":    subagentCount,
		"dailyMemoryCount": dailyMemoryCount,
	})
}

func fileExists(p string) bool {
	st, err := os.Stat(p)
	return err == nil && !st.IsDir()
}

func countDirs(dir string) int {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return 0
	}
	n := 0
	for _, e := range entries {
		if e.IsDir() && !strings.HasPrefix(e.Name(), ".") {
			n++
		}
	}
	return n
}

func countFilesWithExt(dir, ext string) int {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return 0
	}
	n := 0
	for _, e := range entries {
		if !e.IsDir() && strings.HasSuffix(strings.ToLower(e.Name()), ext) {
			n++
		}
	}
	return n
}

type fileNode struct {
	Name     string      `json:"name"`
	Path     string      `json:"path"`
	Type     string      `json:"type"`
	Size     *int64      `json:"size,omitempty"`
	Children []*fileNode `json:"children,omitempty"`
}

func workspaceFileError(c *gin.Context, err error) {
	switch {
	case errors.Is(err, errPathTraversal):
		writeErr(c, 400, "invalid path")
	case errors.Is(err, pgx.ErrNoRows), errors.Is(err, os.ErrNotExist), errors.Is(err, syscall.ENOTDIR), errors.Is(err, syscall.EISDIR):
		writeErr(c, 404, "file not found")
	case errors.Is(err, errWorkspaceFileConflict), errors.Is(err, errSubagentExists), errors.Is(err, errSubagentChanged):
		writeErr(c, 409, err.Error())
	default:
		writeErr(c, 500, err.Error())
	}
}

func (s *Server) applyWorkspaceFileEdit(c *gin.Context, agent agentRow, disk string, edit workspaceFileEdit) {
	scope, id := agent.resolveDefinitionScope()
	if err := s.editWorkspaceFiles(c.Request.Context(), agent.OwnerID, scope, id, disk, edit); err != nil {
		workspaceFileError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}

func (s *Server) workspaceFiles(c *gin.Context) {
	ws, agent, ok := s.resolveAgentFileWorkspace(c)
	if !ok {
		return
	}
	recursive := c.Query("recursive") != "false"
	scope, id := agent.resolveDefinitionScope()
	ctx := c.Request.Context()
	var v workspaceFileView
	err := s.readWorkspaceScope(ctx, agent.OwnerID, scope, id, func(tx pgx.Tx) error {
		var err error
		v, err = loadWorkspaceFileView(ctx, tx, agent.OwnerID, scope, id, ws, "", "", recursive)
		return err
	})
	if err != nil {
		workspaceFileError(c, err)
		return
	}
	c.JSON(http.StatusOK, v.tree(recursive))
}

func (s *Server) workspaceReadFile(c *gin.Context) {
	ws, agent, ok := s.resolveAgentFileWorkspace(c)
	if !ok {
		return
	}
	path, err := workspaceFilePath(c.Query("path"))
	if err != nil {
		workspaceFileError(c, err)
		return
	}
	scope, id := agent.resolveDefinitionScope()
	data, err := s.readWorkspaceFile(c.Request.Context(), agent.OwnerID, scope, id, ws, path)
	if err != nil {
		workspaceFileError(c, err)
		return
	}
	c.Data(http.StatusOK, "text/plain; charset=utf-8", data)
}

func (s *Server) workspaceWriteFile(c *gin.Context) {
	ws, agent, ok := s.resolveAgentFileWorkspace(c)
	if !ok {
		return
	}
	rel := c.Query("path")
	var req struct {
		Content          string  `json:"content"`
		ExpectedRevision *string `json:"expectedRevision"`
	}
	if err := c.ShouldBindJSON(&req); err != nil {
		writeErr(c, http.StatusBadRequest, "content required")
		return
	}
	s.writeAgentFileText(c, agent, ws, rel, req.Content, req.ExpectedRevision, false)
}

func (s *Server) writeAgentFileText(c *gin.Context, agent agentRow, disk, raw, content string, bodyRevision *string, createOnly bool) {
	path, err := workspaceFilePath(raw)
	if err != nil {
		workspaceFileError(c, err)
		return
	}
	revision, conditional := c.GetQuery("expectedRevision")
	if bodyRevision != nil {
		if conditional && revision != *bodyRevision {
			writeErr(c, 400, "conflicting expectedRevision")
			return
		}
		revision, conditional = *bodyRevision, true
	}
	if conditional && revision == "" {
		writeErr(c, 400, "expectedRevision cannot be empty")
		return
	}
	scope, id := agent.resolveDefinitionScope()
	if err := s.writeDraftFile(c.Request.Context(), agent.OwnerID, scope, id, path, content, disk, revision, createOnly); err != nil {
		workspaceFileError(c, err)
		return
	}
	c.Status(http.StatusNoContent)
}

func (s *Server) workspaceCreateFile(c *gin.Context) {
	ws, agent, ok := s.resolveAgentFileWorkspace(c)
	if !ok {
		return
	}
	if c.Query("type") != "" && c.Query("type") != "file" {
		writeTextErr(c, http.StatusBadRequest, "only type=file is supported")
		return
	}
	s.writeAgentFileText(c, agent, ws, c.Query("path"), "", nil, true)
}

func (s *Server) workspaceMoveFile(c *gin.Context) {
	ws, agent, ok := s.resolveAgentFileWorkspace(c)
	if !ok {
		return
	}
	var req struct {
		From string `json:"from"`
		To   string `json:"to"`
	}
	if err := c.ShouldBindJSON(&req); err != nil || req.From == "" || req.To == "" {
		writeErr(c, http.StatusBadRequest, "from and to required")
		return
	}
	from, err := workspaceFilePath(req.From)
	if err != nil {
		workspaceFileError(c, err)
		return
	}
	to, err := workspaceFilePath(req.To)
	if err != nil {
		workspaceFileError(c, err)
		return
	}
	s.applyWorkspaceFileEdit(c, agent, ws, workspaceFileEdit{from: from, to: to})
}

func (s *Server) workspaceDeleteFile(c *gin.Context) {
	ws, agent, ok := s.resolveAgentFileWorkspace(c)
	if !ok {
		return
	}
	path, err := workspaceFilePath(c.Query("path"))
	if err != nil {
		workspaceFileError(c, err)
		return
	}
	revision, conditional := c.GetQuery("expectedRevision")
	if conditional && revision == "" {
		writeErr(c, 400, "expectedRevision cannot be empty")
		return
	}
	s.applyWorkspaceFileEdit(c, agent, ws, workspaceFileEdit{from: path, expected: revision})
}

func (s *Server) workspaceUpload(c *gin.Context) {
	ws, agent, ok := s.resolveAgentFileWorkspace(c)
	if !ok {
		return
	}
	file, err := c.FormFile("file")
	if err != nil {
		writeTextErr(c, http.StatusBadRequest, "file field required")
		return
	}
	path, err := workspaceFilePath(c.Query("path"))
	if err != nil {
		workspaceFileError(c, err)
		return
	}
	src, err := file.Open()
	if err != nil {
		workspaceFileError(c, err)
		return
	}
	defer src.Close()
	content, text, err := privateText(src)
	if err != nil {
		workspaceFileError(c, err)
		return
	}
	if text {
		s.writeAgentFileText(c, agent, ws, path, content, nil, false)
		return
	}
	tmp, err := os.CreateTemp(ws, ".draft-upload-")
	if err != nil {
		workspaceFileError(c, err)
		return
	}
	defer os.Remove(tmp.Name())
	if _, err = src.Seek(0, io.SeekStart); err == nil {
		_, err = io.Copy(tmp, src)
	}
	if err = errors.Join(err, tmp.Close()); err != nil {
		workspaceFileError(c, err)
		return
	}
	s.applyWorkspaceFileEdit(c, agent, ws, workspaceFileEdit{to: path, upload: tmp.Name()})
}

func (s *Server) listSubagents(c *gin.Context) {
	owner := currentResourceOwner(c)
	agentID := c.Param("id")
	ws, a, err := s.resolveAgentWorkspace(c.Request.Context(), owner, agentID)
	if err != nil {
		writeErr(c, http.StatusNotFound, "agent not found")
		return
	}
	scopeType, scopeID := a.resolveDefinitionScope()
	s.listSubagentDrafts(c, owner, scopeType, scopeID, ws)
}

func (s *Server) listSubagentDrafts(c *gin.Context, owner, scopeType, scopeID, disk string) {
	ctx := c.Request.Context()
	files, err := s.listWorkspaceFileContents(ctx, owner, scopeType, scopeID, "subagents")
	if err != nil {
		writeErr(c, 500, err.Error())
		return
	}
	candidates := map[string]bool{}
	for _, dir := range []string{"subagents", "agents"} {
		entries, err := os.ReadDir(filepath.Join(disk, dir))
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			writeErr(c, 500, err.Error())
			return
		}
		for _, entry := range entries {
			name := entry.Name()
			if dir == "subagents" {
				var ok bool
				name, ok = strings.CutSuffix(name, ".md")
				if !ok || entry.IsDir() {
					continue
				}
			} else if !entry.IsDir() {
				continue
			}
			if _, live := files["subagents/"+name+".md"]; !live && validSkillDirectory(name) {
				candidates[name] = true
			}
		}
	}
	if len(candidates) > 0 {
		deleted, err := s.listWorkspaceFilePaths(ctx, owner, deletedDraftScope(scopeType), scopeID, "subagents")
		if err != nil {
			writeErr(c, 500, err.Error())
			return
		}
		for _, path := range deleted {
			if path == "subagents" {
				clear(candidates)
				break
			}
			if name, ok := subagentFileName(path); ok {
				delete(candidates, name)
			}
		}
	}
	if len(candidates) > 0 {
		for name := range candidates {
			_, err = s.persistSubagent(ctx, subagentUpsertReq{CreateOnly: true}, owner, scopeType, scopeID, name, disk, true)
			if err != nil && !errors.Is(err, errSubagentExists) && !errors.Is(err, os.ErrNotExist) {
				writeErr(c, 500, err.Error())
				return
			}
		}
		files, err = s.listWorkspaceFileContents(ctx, owner, scopeType, scopeID, "subagents")
		if err != nil {
			writeErr(c, 500, err.Error())
			return
		}
	}
	list := []gin.H{}
	for path, content := range files {
		if !strings.HasPrefix(path, "subagents/") || !strings.HasSuffix(path, ".md") {
			continue
		}
		name := strings.TrimSuffix(strings.TrimPrefix(path, "subagents/"), ".md")
		info := parseSubagentMarkdown(content)
		info["name"] = name
		list = append(list, info)
	}
	c.JSON(http.StatusOK, list)
}

func (s *Server) upsertSubagent(c *gin.Context) {
	owner := currentResourceOwner(c)
	agentID := c.Param("id")
	ws, a, err := s.resolveAgentWorkspace(c.Request.Context(), owner, agentID)
	if err != nil {
		writeErr(c, http.StatusNotFound, "agent not found")
		return
	}
	name := c.Param("name")
	var req subagentUpsertReq
	if err := c.ShouldBindJSON(&req); err != nil {
		writeErr(c, http.StatusBadRequest, "invalid body")
		return
	}
	if req.Description == "" {
		req.Description = name
	}
	scopeType, scopeID := a.resolveDefinitionScope()
	if s.saveSubagentFile(c, req, owner, scopeType, scopeID, name, ws) {
		removeLegacySubagent(ws, name)
	}
}

func removeLegacySubagent(disk, name string) {
	dir := filepath.Join(disk, "agents", name)
	_ = os.Remove(filepath.Join(dir, "AGENT.md"))
	_ = os.Remove(dir) // Only if empty. Other files belong to the user.
}

var (
	errSubagentExists  = errors.New("A subagent with this name already exists. Open it to edit or choose another name.")
	errSubagentPath    = errors.New("Managed subagents support isolated or shared workspaces without a custom workspace path.")
	errSubagentChanged = errors.New("Subagent changed. Go back and reopen it to edit the latest version.")
)

// New clients distinguish Add from Edit. Legacy PUTs remain upserts.
func (s *Server) saveSubagentFile(c *gin.Context, req subagentUpsertReq, owner, scopeType, scopeID, name, disk string) bool {
	if !validSkillDirectory(name) {
		writeErr(c, http.StatusBadRequest, "invalid subagent name")
		return false
	}
	md, err := s.persistSubagent(c.Request.Context(), req, owner, scopeType, scopeID, name, disk, false)
	if err != nil {
		status := http.StatusInternalServerError
		switch {
		case errors.Is(err, errSubagentExists), errors.Is(err, errSubagentChanged), errors.Is(err, errWorkspaceFileConflict):
			status = http.StatusConflict
		case errors.Is(err, pgx.ErrNoRows):
			status = http.StatusNotFound
		case errors.Is(err, errSubagentPath):
			status = http.StatusBadRequest
		}
		writeErr(c, status, err.Error())
		return false
	}
	info := parseSubagentMarkdown(md)
	info["name"], info["sourceAgentId"] = name, nullStr(req.SourceAgentID)
	c.JSON(http.StatusOK, info)
	return true
}

func (s *Server) persistSubagent(ctx context.Context, req subagentUpsertReq, owner, scopeType, scopeID, name, disk string, importing bool) (string, error) {
	path := "subagents/" + name + ".md"
	var md string
	err := s.mutateDraftFile(ctx, owner, scopeType, scopeID, path, disk, req.ExpectedRevision, func(tx pgx.Tx, current *string) (*string, error) {
		legacyPath := "agents/" + name + "/AGENT.md"
		var legacyDeleted bool
		if req.CreateOnly {
			if current != nil {
				return nil, errSubagentExists
			}
			// Directory tombstones also hide legacy definitions known only to this replica.
			var deleted bool
			if err := tx.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM workspace_files WHERE owner_id=$1
				AND scope_type=$2 AND scope_id=$3 AND (path=$4 OR starts_with($4,path||'/'))),
				EXISTS (SELECT 1 FROM workspace_files WHERE owner_id=$1 AND scope_type=$2
				AND scope_id=$3 AND (path=$5 OR starts_with($5,path||'/')))`,
				owner, deletedDraftScope(scopeType), scopeID, path, legacyPath).Scan(&deleted, &legacyDeleted); err != nil {
				return nil, err
			}
			if importing && deleted {
				return nil, errSubagentExists
			}
			if !importing && !deleted && (fileExists(filepath.Join(disk, path)) || !legacyDeleted && fileExists(filepath.Join(disk, legacyPath))) {
				return nil, errSubagentExists
			}
		}
		var err error
		if importing {
			// Read under the same lock as regular file writes. Prefer canonical markdown.
			content, readErr := os.ReadFile(filepath.Join(disk, path))
			if errors.Is(readErr, os.ErrNotExist) && !legacyDeleted {
				content, readErr = os.ReadFile(filepath.Join(disk, legacyPath))
				md = buildSubagentMarkdown(subagentUpsertReq{Description: name, InlineBody: new(string(content))})
			} else {
				md = string(content)
			}
			if readErr != nil {
				return nil, readErr
			}
		} else {
			md, err = req.draftMarkdown(current, scopeType == scopeTypeWorkspace)
			if err != nil {
				return nil, err
			}
		}
		return &md, saveDraftRow(ctx, tx, owner, scopeType, scopeID, path, md, req.CreateOnly)
	})
	return md, err
}

func (s *Server) subagentFromAgent(c *gin.Context) {
	var req struct {
		SourceAgentID string `json:"sourceAgentId"`
		Name          string `json:"name"`
	}
	if err := c.ShouldBindJSON(&req); err != nil || req.SourceAgentID == "" {
		writeErr(c, http.StatusBadRequest, "sourceAgentId required")
		return
	}
	name := req.Name
	if name == "" {
		name = req.SourceAgentID
	}
	c.Params = append(c.Params, gin.Param{Key: "name", Value: name})
	src, err := s.loadAgent(c.Request.Context(), currentResourceOwner(c), req.SourceAgentID)
	if err != nil {
		writeErr(c, http.StatusNotFound, "source agent not found")
		return
	}
	desc := ""
	if src.Description != nil {
		desc = *src.Description
	}
	body := "# " + src.Name + "\n\n" + desc + "\n"
	if src.SysPrompt != nil && *src.SysPrompt != "" {
		body += "\n" + *src.SysPrompt + "\n"
	}
	c.Request.Body = io.NopCloser(strings.NewReader(mustJSON(gin.H{
		"description":   desc,
		"inlineBody":    body,
		"sourceAgentId": req.SourceAgentID,
		"createOnly":    true,
		"model":         deref(src.Model),
		"maxIters":      src.MaxIters,
	})))
	c.Request.Header.Set("Content-Type", "application/json")
	s.upsertSubagent(c)
}

func (s *Server) deleteSubagent(c *gin.Context) {
	owner := currentResourceOwner(c)
	ws, a, err := s.resolveAgentWorkspace(c.Request.Context(), owner, c.Param("id"))
	if err != nil {
		writeErr(c, http.StatusNotFound, "agent not found")
		return
	}
	name := c.Param("name")
	scopeType, scopeID := a.resolveDefinitionScope()
	if s.removeSubagent(c, owner, scopeType, scopeID, name, ws) {
		removeLegacySubagent(ws, name)
	}
}

func (s *Server) removeSubagent(c *gin.Context, owner, scopeType, scopeID, name, disk string) bool {
	if !validSkillDirectory(name) {
		writeErr(c, http.StatusBadRequest, "invalid subagent name")
		return false
	}
	return s.removeDraftFile(c, owner, scopeType, scopeID, "subagents/"+name+".md", disk)
}

func (s *Server) removeDraftFile(c *gin.Context, owner, scopeType, scopeID, path, disk string) bool {
	expected, conditional := c.GetQuery("expectedRevision")
	if conditional && expected == "" {
		writeErr(c, http.StatusBadRequest, "expectedRevision cannot be empty")
		return false
	}
	err := s.deleteDraftFile(c.Request.Context(), owner, scopeType, scopeID, path, disk, expected)
	if errors.Is(err, errPathTraversal) {
		writeErr(c, 400, err.Error())
		return false
	}
	if errors.Is(err, pgx.ErrNoRows) {
		writeErr(c, 404, "workspace not found")
		return false
	}
	if errors.Is(err, errSubagentChanged) {
		writeErr(c, http.StatusConflict, err.Error())
		return false
	}
	if err != nil {
		writeErr(c, http.StatusInternalServerError, err.Error())
		return false
	}
	c.Status(http.StatusNoContent)
	return true
}
