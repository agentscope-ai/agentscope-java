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
	"errors"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
)

// Only a revision number is sent to RocketMQ.
const modelCatalogSQL = `
CREATE TABLE managed_model_catalog (
 singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
 revision BIGINT NOT NULL, document JSONB NOT NULL
);
INSERT INTO managed_model_catalog(revision,document) VALUES(0,'{"providers":[],"models":[],"defaultAlias":"default"}');
`

type modelProvider struct {
	ID         string `json:"id"`
	API        string `json:"api"`
	BaseURL    string `json:"baseUrl"`
	Key        string `json:"apiKey,omitempty"`
	Sealed     string `json:"sealed,omitempty"`
	Configured bool   `json:"configured,omitempty"`
}
type modelEntry struct {
	Alias         string   `json:"alias"`
	Provider      string   `json:"provider"`
	ID            string   `json:"id"`
	Scopes        []string `json:"scopes"`
	ContextWindow int      `json:"contextWindow,omitempty"`
	OutputLimit   int      `json:"outputLimit,omitempty"`
	Parameters    struct {
		Temperature *float64 `json:"temperature,omitempty"`
		TopP        *float64 `json:"topP,omitempty"`
		MaxTokens   *int     `json:"maxTokens,omitempty"`
	} `json:"parameters"`
}
type modelCatalog struct {
	Revision     int64           `json:"revision"`
	Providers    []modelProvider `json:"providers"`
	Models       []modelEntry    `json:"models"`
	DefaultAlias string          `json:"defaultAlias"`
}

const maxCatalogModels = 200

var modelName = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,95}$`)

func (s *Server) readModelCatalog(ctx context.Context) (modelCatalog, error) {
	var cat modelCatalog
	var data []byte
	var revision int64
	err := s.db.Pool.QueryRow(ctx, "SELECT revision,document FROM managed_model_catalog WHERE singleton").Scan(&revision, &data)
	if err == nil {
		err = json.Unmarshal(data, &cat)
	}
	cat.Revision = revision
	return cat, err
}

func (cat *modelCatalog) redact() {
	for i := range cat.Providers {
		p := &cat.Providers[i]
		p.Configured = p.Sealed != ""
		p.Sealed = ""
		p.Key = ""
	}
}

func (s *Server) prepareCatalog(cat *modelCatalog, old modelCatalog) error {
	if len(cat.Models) > maxCatalogModels || len(cat.Providers) > 64 || cat.Providers == nil || cat.Models == nil {
		return errors.New("Invalid model catalog")
	}
	prior := map[string]modelProvider{}
	for _, p := range old.Providers {
		prior[p.ID] = p
	}
	providers := map[string]bool{}
	for i := range cat.Providers {
		p := &cat.Providers[i]
		p.Configured = false
		p.Sealed = ""
		p.BaseURL = strings.TrimRight(strings.TrimSpace(p.BaseURL), "/")
		endpoint, err := url.Parse(p.BaseURL)
		if !modelName.MatchString(p.ID) || providers[p.ID] || err != nil || endpoint.Hostname() == "" || endpoint.User != nil || endpoint.RawQuery != "" || endpoint.Fragment != "" || endpoint.ForceQuery || len(p.BaseURL) > 2048 || (endpoint.Scheme != "https" && endpoint.Scheme != "http") {
			return errors.New("Invalid provider name or base URL")
		}
		if p.API != "openai-completions" && p.API != "openai-responses" && p.API != "anthropic-messages" {
			return errors.New("Unsupported model API")
		}
		providers[p.ID] = true
		if p.Key != "" {
			if strings.TrimSpace(p.Key) != p.Key || strings.ContainsAny(p.Key, "\r\n") || len(p.Key) > 8192 {
				return errors.New("Invalid API key")
			}
			encrypted, err := encryptAESGCM(s.vaultKey, p.Key)
			if err != nil {
				return errors.New("Unable to protect API key")
			}
			p.Sealed = encodeB64(encrypted)
			p.Key = ""
		} else {
			prev := prior[p.ID]
			if prev.Sealed == "" || prev.BaseURL != p.BaseURL || prev.API != p.API {
				return errors.New("Enter a new API key for new or changed endpoints")
			}
			p.Sealed = prev.Sealed
		}
	}
	aliases := map[string]bool{"default": true}
	for _, m := range cat.Models {
		if aliases[m.Alias] || !modelName.MatchString(m.Alias) || !providers[m.Provider] || strings.TrimSpace(m.ID) == "" || len(m.ID) > 256 {
			return errors.New("Check model alias, provider and model ID")
		}
		aliases[m.Alias] = true
		if len(m.Scopes) > 200 {
			return errors.New("Too many scopes")
		}
		for _, scope := range m.Scopes {
			t, n, ok := strings.Cut(scope, "/")
			if !ok || !modelName.MatchString(t) || !modelName.MatchString(n) {
				return errors.New("Use tenant/namespace for each scope")
			}
		}
		if cat.DefaultAlias == m.Alias && len(m.Scopes) > 0 {
			return errors.New("The platform default must be available in all namespaces")
		}
	}
	if cat.DefaultAlias == "" {
		cat.DefaultAlias = "default"
	}
	return nil
}

func (s *Server) modelService(ctx context.Context, action string, data gin.H) (json.RawMessage, error) {
	data["action"] = action
	data["context"] = gin.H{"version": 1, "permissionExpiresAt": time.Now().Add(15 * time.Second).UnixMilli()}
	return s.managedRuntimePost(ctx, "", "/internal/platform/models", data)
}

func (s *Server) InternalModelCatalog(c *gin.Context) {
	cat, err := s.readModelCatalog(c.Request.Context())
	if err != nil {
		writeErr(c, 503, "Model catalog unavailable")
		return
	}
	c.JSON(200, cat)
}

func (s *Server) ModelOptions(c *gin.Context, tenant, namespace string) {
	if tenant == "" || namespace == "" {
		writeErr(c, 400, "Namespace required")
		return
	}
	raw, err := s.modelService(c.Request.Context(), "options", gin.H{"tenant": tenant, "namespace": namespace})
	if err != nil {
		writeErr(c, 503, "Model options unavailable")
		return
	}
	c.Data(200, "application/json", raw)
}

func (s *Server) getModelCatalog(c *gin.Context) {
	if !s.requireAdmin(c) {
		return
	}
	cat, err := s.readModelCatalog(c.Request.Context())
	if err != nil {
		writeErr(c, 503, "Model catalog unavailable")
		return
	}
	c.JSON(200, catalogView(cat))
}

func (s *Server) saveModelCatalog(c *gin.Context) {
	if !s.requireAdmin(c) {
		return
	}
	ctx := c.Request.Context()
	var request struct {
		modelCatalog
		SyncProvider string `json:"syncProvider"`
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 1<<20)
	if c.ShouldBindJSON(&request) != nil {
		writeErr(c, 400, "Invalid model catalog")
		return
	}
	cat := request.modelCatalog
	old, err := s.readModelCatalog(ctx)
	if err != nil {
		writeErr(c, 503, "Model catalog unavailable")
		return
	}
	if cat.Revision != old.Revision {
		writeErr(c, 409, "Catalog changed. Reload before saving.")
		return
	}
	if err = s.prepareCatalog(&cat, old); err != nil {
		writeErr(c, 400, err.Error())
		return
	}
	var sync *modelSync
	if request.SyncProvider != "" {
		sync, err = s.syncModels(ctx, &cat, request.SyncProvider)
		if err != nil {
			writeErr(c, 400, err.Error())
			return
		}
	}
	cat.Revision++
	if _, err = s.modelService(ctx, "validate", gin.H{"catalog": cat}); err != nil {
		writeErr(c, 422, "Check provider URL, credentials, model limits and default alias. Use HTTPS or a deployed endpoint.")
		return
	}
	tx, err := s.db.Pool.Begin(ctx)
	if err != nil {
		writeErr(c, 503, "Catalog unavailable")
		return
	}
	defer tx.Rollback(ctx)
	data, _ := json.Marshal(cat)
	result, err := tx.Exec(ctx, `UPDATE managed_model_catalog SET revision=$1, document=$2 WHERE singleton AND revision=$3`, cat.Revision, data, old.Revision)
	if err == nil && result.RowsAffected() != 1 {
		writeErr(c, 409, "Catalog changed. Reload before saving.")
		return
	}
	if err == nil {
		_, err = tx.Exec(ctx, `INSERT INTO policy_change_outbox(payload) VALUES(jsonb_build_object('kind','models','revision',$1::bigint))`, cat.Revision)
	}
	if err != nil || tx.Commit(ctx) != nil {
		writeErr(c, 503, "Could not save model catalog")
		return
	}
	_, err = s.modelService(ctx, "apply", gin.H{"catalog": cat})
	c.JSON(200, gin.H{"catalog": catalogView(cat), "pending": err != nil, "sync": sync})
}

func (s *Server) testModel(c *gin.Context) {
	if !s.requireAdmin(c) {
		return
	}
	var body struct {
		Alias string `json:"alias"`
	}
	if c.ShouldBindJSON(&body) != nil || body.Alias == "" {
		writeErr(c, 400, "Select a model")
		return
	}
	raw, err := s.modelService(c.Request.Context(), "test", gin.H{"alias": body.Alias})
	if err != nil {
		writeErr(c, 502, "Connection test failed. Check endpoint, API key and model access.")
		return
	}
	c.Data(200, "application/json", raw)
}
