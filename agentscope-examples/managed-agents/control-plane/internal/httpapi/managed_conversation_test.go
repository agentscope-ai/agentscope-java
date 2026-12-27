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

package httpapi

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/internal/product"
	"github.com/gin-gonic/gin"
)

func TestManagedConversationPreservesNativeAdmissionErrors(t *testing.T) {
	for _, status := range []int{http.StatusConflict, http.StatusForbidden, http.StatusTooManyRequests, http.StatusServiceUnavailable} {
		t.Run(http.StatusText(status), func(t *testing.T) {
			out := httptest.NewRecorder()
			ctx, _ := gin.CreateTestContext(out)
			err := fmt.Errorf("native submit: %w", &product.ManagedServiceError{StatusCode: status, Message: "rejected"})
			writeConversationTurnError(ctx, err)
			if out.Code != status {
				t.Fatalf("admission status became retryable/unrelated: %d %s", out.Code, out.Body)
			}
		})
	}
}
