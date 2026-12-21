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
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestModelCatalogProtectsSecretsAndValidatesScope(t *testing.T) {
	s := Server{vaultKey: vaultKey("test", "")}
	doc := modelCatalog{Providers: []modelProvider{{ID: "vendor", Key: "secret-key", API: "openai-completions", BaseURL: "https://example.com/v1/"}}, Models: []modelEntry{{ID: "small", Alias: "fast", Provider: "vendor", Scopes: []string{"t/n"}}}}
	if err := s.prepareCatalog(&doc, modelCatalog{}); err != nil {
		t.Fatal(err)
	}
	secret := doc.Providers[0].Sealed
	data, _ := json.Marshal(doc)
	if secret == "" || strings.Contains(string(data), "secret-key") {
		t.Fatal("unsealed credential")
	}
	var view modelCatalog
	json.Unmarshal(data, &view)
	view.redact()
	output, _ := json.Marshal(view)
	if strings.Contains(string(output), secret) || !view.Providers[0].Configured {
		t.Fatal("leaked encrypted key")
	}
	view.Providers[0].Sealed = "injected"
	if err := s.prepareCatalog(&view, doc); err != nil || view.Providers[0].Sealed != secret {
		t.Fatal("lost credential")
	}
	view.DefaultAlias = "fast"
	if s.prepareCatalog(&view, doc) == nil {
		t.Fatal("scoped default accepted")
	}
	view.DefaultAlias = "default"
	view.Providers[0].BaseURL = "https://another.example"
	if s.prepareCatalog(&view, doc) == nil {
		t.Fatal("silently redirected credential")
	}
}

func TestProviderModelSync(t *testing.T) {
	runtime := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var request struct {
			Action   string
			Provider modelProvider
		}
		if json.NewDecoder(r.Body).Decode(&request) != nil {
			t.Error("invalid request")
			return
		}
		switch request.Action {
		case "discover":
			if request.Provider.Key != "" || request.Provider.Sealed == "" || request.Provider.ID != "gateway" {
				t.Error("unexpected discovery or plaintext key")
			}
			w.Write([]byte(`["org/chat","org/chat","text-embedding-3-large","qwen-plus","fixture"]`))
		case "options":
			w.Write([]byte(`{"items":[{"alias":"fixture","deployed":true}]}`))
		default:
			t.Error("unexpected operation")
		}
	}))
	defer runtime.Close()
	s := Server{cfg: Config{AgentServiceURL: runtime.URL}, vaultKey: vaultKey("test", "")}
	cat := modelCatalog{
		Providers: []modelProvider{
			{ID: "primary", API: "openai-completions", BaseURL: modelPresets[0].BaseURL, Key: "primary-key"},
			{ID: "gateway", API: "openai-completions", BaseURL: "https://example.org/v1", Key: "gateway-key"},
		},
		Models: []modelEntry{{Alias: "my-fast", ID: "qwen-flash", Provider: "primary", Scopes: []string{"t/n"}}},
	}
	if err := s.prepareCatalog(&cat, modelCatalog{}); err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	first, err := s.syncModels(ctx, &cat, "primary")
	if err != nil || first.Source != "preset" || first.Added != len(qwenModels)-1 {
		t.Fatalf("preset sync failed: %v %v", first, err)
	}
	if cat.Models[0].Alias != "my-fast" || cat.Models[0].Scopes[0] != "t/n" {
		t.Fatal("lost existing scoped settings")
	}
	next, err := s.syncModels(ctx, &cat, "gateway")
	if err != nil || next.Source != "provider" || next.Added != 3 {
		t.Fatalf("endpoint sync failed: %v %v", next, err)
	}
	seen := map[string]bool{"fixture": true, "default": true}
	for _, m := range cat.Models {
		if !modelName.MatchString(m.Alias) || seen[m.Alias] {
			t.Fatalf("invalid or reused alias %q", m.Alias)
		}
		seen[m.Alias] = true
	}
	if !seen["org-chat"] || !seen["gateway:qwen-plus"] || !seen["gateway:fixture"] {
		t.Fatal("missing aliases")
	}
	retry, err := s.syncModels(ctx, &cat, "gateway")
	if err != nil || retry.Added != 0 || cat.DefaultAlias != "default" {
		t.Fatal("sync must be idempotent and preserve the platform default")
	}
}

func TestPresetSelectionUsesEndpointAndAPI(t *testing.T) {
	for _, p := range modelPresets {
		if len(presetModels(modelProvider{ID: "custom", BaseURL: p.BaseURL, API: p.API})) == 0 {
			t.Fatalf("no preset for %q", p.Name)
		}
		if len(presetModels(modelProvider{ID: p.ID, BaseURL: "https://example.org/v1", API: p.API})) != 0 {
			t.Fatal("name alone must not select a provider")
		}
	}
}
