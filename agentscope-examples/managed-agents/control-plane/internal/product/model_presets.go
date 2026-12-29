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
	"regexp"
	"strconv"
	"strings"

	"github.com/gin-gonic/gin"
)

type modelPreset struct {
	Name    string   `json:"name"`
	ID      string   `json:"id"`
	API     string   `json:"api"`
	BaseURL string   `json:"baseUrl"`
	Models  []string `json:"models"`
}

// Only list text models intended for agent conversations. A preset never makes
// a network request or infers a credential destination from a provider name.
var qwenModels = []string{"qwen-plus", "qwen-flash", "qwen3-max", "qwen3.5-plus"}
var openAIModels = []string{"gpt-5-mini", "gpt-4.1", "gpt-4.1-mini", "gpt-4.1-nano"}
var modelPresets = []modelPreset{
	{"Alibaba Cloud · DashScope", "dashscope", "openai-completions", "https://dashscope.aliyuncs.com/compatible-mode/v1", qwenModels},
	{"Alibaba Cloud · DashScope International", "dashscope-intl", "openai-completions", "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", qwenModels},
	{"OpenAI · Chat Completions", "openai", "openai-completions", "https://api.openai.com/v1", openAIModels},
	{"OpenAI · Responses", "openai-responses", "openai-responses", "https://api.openai.com/v1", openAIModels},
	{"Anthropic", "anthropic", "anthropic-messages", "https://api.anthropic.com", []string{"claude-sonnet-4-6", "claude-opus-4-6", "claude-haiku-4-5"}},
	{"DeepSeek", "deepseek", "openai-completions", "https://api.deepseek.com", []string{"deepseek-flash", "deepseek-v4-pro"}},
}

var dashScopeWorkspace = regexp.MustCompile(`^https://[a-z0-9-]+\.[a-z0-9-]+\.maas\.aliyuncs\.com/compatible-mode/v1$`)

func presetModels(p modelProvider) []string {
	if p.API == "openai-completions" && dashScopeWorkspace.MatchString(p.BaseURL) {
		return qwenModels
	}
	for _, preset := range modelPresets {
		if p.API == preset.API && (p.BaseURL == preset.BaseURL || p.BaseURL == preset.BaseURL+"/v1" && preset.ID == "deepseek") {
			return preset.Models
		}
	}
	return nil
}

type adminCatalog struct {
	modelCatalog
	Presets []modelPreset `json:"presets"`
}

func catalogView(cat modelCatalog) adminCatalog {
	cat.redact()
	return adminCatalog{cat, modelPresets}
}

type modelSync struct {
	Source  string `json:"source"`
	Added   int    `json:"added"`
	Limited bool   `json:"limited"`
}

var invalidAlias = regexp.MustCompile(`[^a-zA-Z0-9_.:-]+`)
var nonChatModel = regexp.MustCompile(`(?i)(^|[-_./:])(embed(ding(s)?)?|rerank(er)?|moderation|whisper|dall-e|image|audio|tts|transcribe|realtime|sora|babbage|davinci)([-_./:0-9]|$)`)

// Sync is additive and explicit. A normal save (including deletion or key
// rotation) never reimports a model or overwrites an administrator's settings.
func (cat *modelCatalog) addModels(provider string, ids []string, reserved map[string]bool, result *modelSync) {
	known := map[string]bool{}
	for _, m := range cat.Models {
		reserved[m.Alias] = true
		if m.Provider == provider {
			known[m.ID] = true
		}
	}
	for _, id := range ids {
		if len(id) > 256 || strings.ContainsAny(id, "\r\n\t ") || known[id] || nonChatModel.MatchString(id) {
			continue
		}
		base := strings.Trim(invalidAlias.ReplaceAllString(id, "-"), "._:-")
		if base == "" {
			continue
		}
		if len(cat.Models) >= maxCatalogModels {
			result.Limited = true
			break
		}
		alias := base[:min(len(base), 96)]
		if reserved[alias] {
			base = provider + ":" + base
			alias = base[:min(len(base), 96)]
			for i := 2; reserved[alias]; i++ {
				suffix := "-" + strconv.Itoa(i)
				alias = base[:min(len(base), 96-len(suffix))] + suffix
			}
		}
		known[id], reserved[alias] = true, true
		cat.Models = append(cat.Models, modelEntry{Alias: alias, Provider: provider, ID: id, Scopes: []string{}})
		result.Added++
	}
}

func (s *Server) syncModels(ctx context.Context, cat *modelCatalog, id string) (*modelSync, error) {
	for _, provider := range cat.Providers {
		if provider.ID != id {
			continue
		}
		result := &modelSync{Source: "preset"}
		ids := presetModels(provider)
		if len(ids) == 0 {
			result.Source = "provider"
			raw, err := s.modelService(ctx, "discover", gin.H{"provider": provider})
			if err != nil || json.Unmarshal(raw, &ids) != nil || len(ids) == 0 {
				result.Source = "unavailable"
				return result, nil
			}
		}
		// Environment aliases are owned by Agent Service, outside the editable catalog.
		raw, err := s.modelService(ctx, "options", gin.H{"tenant": "", "namespace": ""})
		var deployed struct {
			Items []struct {
				Alias    string
				Deployed bool
			}
		}
		if err != nil || json.Unmarshal(raw, &deployed) != nil {
			return nil, errors.New("Could not read deployment model aliases")
		}
		reserved := map[string]bool{"default": true}
		for _, item := range deployed.Items {
			if item.Deployed {
				reserved[item.Alias] = true
			}
		}
		cat.addModels(id, ids, reserved, result)
		return result, nil
	}
	return nil, errors.New("Unknown model provider")
}
