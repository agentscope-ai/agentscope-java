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
	"strings"
	"testing"

	"github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/internal/runtimehost/provider"
)

func TestBuildAndParseSubagentMarkdown(t *testing.T) {
	max := 12
	md := buildSubagentMarkdown(subagentUpsertReq{
		Description:   "Reviews code",
		Model:         "qwen3-max",
		MaxIters:      &max,
		Tools:         []string{"read_file", "grep_files"},
		WorkspaceMode: "isolated",
		InlineBody:    new("You are a reviewer.\n"),
	})
	if !strings.HasPrefix(md, "---\n") {
		t.Fatalf("expected YAML frontmatter, got: %q", md[:40])
	}
	if !strings.Contains(md, "description: Reviews code") {
		t.Fatalf("missing description: %s", md)
	}
	if !strings.Contains(md, "maxIters: 12") {
		t.Fatalf("missing maxIters: %s", md)
	}
	info := parseSubagentMarkdown(md)
	if info["description"] != "Reviews code" {
		t.Fatalf("parse description: %#v", info["description"])
	}
	if info["model"] != "qwen3-max" {
		t.Fatalf("parse model: %#v", info["model"])
	}
}

func TestProductToHarnessToolName(t *testing.T) {
	if got := productToHarnessToolName("bash"); got != "execute" {
		t.Fatalf("bash -> %s", got)
	}
	if got := productToHarnessToolName("read"); got != "read_file" {
		t.Fatalf("read -> %s", got)
	}
	if got := productToHarnessToolName("web_fetch"); got != "web_fetch" {
		t.Fatalf("web_fetch -> %s", got)
	}
}

// Codex inherits its parent permissions. Qoder applies its parent policy when
// no native tools are listed. Explicit empty grants are distinct only in Managed.
func TestSavedChildEmptyGrantsKeepHostedSemantics(t *testing.T) {
	var projections []string
	for _, grants := range [][]string{nil, {}} {
		md := buildSubagentMarkdown(subagentUpsertReq{Description: "Review", WorkspaceMode: "shared", Tools: grants})
		info := parseSubagentMarkdown(md)
		actual, present := info["tools"]
		if present != (grants != nil) || mustJSON(actual) != mustJSON(grants) {
			t.Fatalf("grant did not round trip: %v, %v", info, grants)
		}
		def := &provider.AgentDefinition{Files: map[string]string{"subagents/review.md": md}}
		children, err := provider.NativeSubagents(def, "codex")
		if err != nil || len(children) != 1 || len(children[0].Tools) != 0 {
			t.Fatalf("Codex child %+v: %v", children, err)
		}
		qoder, err := provider.QoderSubagentsJSON(def)
		if err != nil {
			t.Fatal(err)
		}
		projections = append(projections, qoder)
	}
	if projections[0] != projections[1] || strings.Contains(projections[0], `"tools"`) {
		t.Fatalf("Qoder native grants changed: %v", projections)
	}
}

func TestEditLegacyChildFrontmatter(t *testing.T) {
	md := "---\r\ndescription: 'Review: code'\r\nworkspace:\r\n  mode: shared\r\ntools:\r\n  - read_file\r\n---\r\nReview carefully.\r\n"
	info := parseSubagentMarkdown(md)
	if info["revision"] != contentDigest(md) || info["workspaceMode"] != "shared" ||
		info["description"] != "Review: code" || info["inlineBody"] != "Review carefully." ||
		mustJSON(info["tools"]) != `["read_file"]` {
		t.Fatalf("legacy child: %v", info)
	}
}

func TestChildFormDoesNotDiscardUnknownRestrictions(t *testing.T) {
	info := parseSubagentMarkdown("---\ndescription: Review\ntools: []\ncustomPolicy: restricted\n---\nReview.")
	if info["parseError"] == nil {
		t.Fatal("a form edit could silently drop unrepresented frontmatter", info)
	}
}

func TestAgentScopedChildPathRemainsEditable(t *testing.T) {
	req := subagentUpsertReq{WorkspaceMode: "isolated", WorkspacePath: new("existing/child")}
	md, err := req.draftMarkdown(nil, false)
	if err != nil || parseSubagentMarkdown(md)["workspacePath"] != "existing/child" {
		t.Fatalf("agent file path: %q, %v", md, err)
	}
	// The older editor drops the path field when the user switches to shared.
	switched := subagentUpsertReq{ExpectedRevision: contentDigest(md), WorkspaceMode: "shared"}
	next, err := switched.draftMarkdown(&md, false)
	if err != nil || parseSubagentMarkdown(next)["workspacePath"] != nil {
		t.Fatalf("shared child kept the isolated path: %q, %v", next, err)
	}
}
