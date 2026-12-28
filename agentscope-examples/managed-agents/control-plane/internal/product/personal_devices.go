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
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"slices"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/jackc/pgx/v5"
)

// Only a read-only tool may reacquire an expired lease. A write-capable tool
// would need an effect receipt from its execution environment before retrying.
const personalDeviceSQL = `
CREATE TABLE IF NOT EXISTS cp.personal_devices (
 device_id TEXT PRIMARY KEY, owner_id TEXT NOT NULL, label TEXT NOT NULL,
 token_hash TEXT NOT NULL UNIQUE, created_at BIGINT NOT NULL,
 last_seen BIGINT NOT NULL DEFAULT 0, revoked BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX IF NOT EXISTS personal_devices_owner ON cp.personal_devices(owner_id);
CREATE TABLE IF NOT EXISTS cp.device_reads (
 job_id TEXT PRIMARY KEY, device_id TEXT NOT NULL REFERENCES cp.personal_devices(device_id),
 session_id TEXT NOT NULL, turn_id TEXT NOT NULL, execution_id TEXT NOT NULL,
 file_path TEXT NOT NULL, created_at BIGINT NOT NULL, lease TEXT NOT NULL DEFAULT '',
 expires BIGINT NOT NULL DEFAULT 0, result_json TEXT,
 UNIQUE(device_id,session_id,execution_id)
);
CREATE INDEX IF NOT EXISTS device_pending ON cp.device_reads(device_id,created_at) WHERE result_json IS NULL;`

const deviceLease = 30 * time.Second

func deviceSecret() string {
	var b [32]byte
	if _, err := rand.Read(b[:]); err != nil {
		panic(err)
	}
	return hex.EncodeToString(b[:])
}
func deviceDigest(key string) string { return fmt.Sprintf("%x", sha256.Sum256([]byte(key))) }

func (s *Server) registerDevices(r gin.IRouter) {
	// LocalDev skips both user and internal authentication. Never let an
	// anonymous request pair devices or dispatch jobs in this mode.
	if s.cfg.LocalDev {
		r.GET("/api/user/devices", func(c *gin.Context) { c.JSON(200, []gin.H{}) })
		return
	}
	r.POST("/api/user/devices", s.pairDevice)
	r.GET("/api/user/devices", s.listDevices)
	r.DELETE("/api/user/devices/:id", s.revokeDevice)
	r.POST("/api/internal/durable-device", s.dispatchDevice)
}

func deviceCapabilities(extra []string) ([]string, error) {
	result := []string{"device_read_file"}
	for _, tool := range extra {
		switch tool {
		case "device_read_file", "device_list_files", "device_search", "device_write_file", "device_execute", "device_mcp":
			if !slices.Contains(result, tool) {
				result = append(result, tool)
			}
		default:
			return nil, errors.New("unknown device capability")
		}
	}
	return result, nil
}

func (s *Server) PersonalCapabilities(ctx context.Context, owner, id string) ([]string, error) {
	var caps []string
	err := s.db.Pool.QueryRow(ctx, `SELECT capabilities FROM personal_devices WHERE owner_id=$1 AND device_id=$2 AND NOT revoked`, owner, id).Scan(&caps)
	return caps, err
}

func (s *Server) pairDevice(c *gin.Context) {
	var input struct {
		Name         string   `json:"name"`
		Capabilities []string `json:"capabilities"`
	}
	if c.ShouldBindJSON(&input) != nil || strings.TrimSpace(input.Name) == "" || len(input.Name) > 100 || strings.ContainsRune(input.Name, 0) {
		writeErr(c, 400, "Device name is required (up to 100 bytes)")
		return
	}
	caps, e := deviceCapabilities(input.Capabilities)
	if e != nil {
		writeErr(c, 400, e.Error())
		return
	}
	token := "hands_" + deviceSecret()
	id := "device_" + deviceSecret()[:32]
	_, err := s.db.Pool.Exec(c.Request.Context(), `INSERT INTO personal_devices(device_id,owner_id,label,token_hash,created_at,capabilities) VALUES($1,$2,$3,$4,$5,$6)`, id, currentUserID(c), strings.TrimSpace(input.Name), deviceDigest(token), nowMillis(), caps)
	if err != nil {
		writeErr(c, 503, "Could not register device")
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(201, gin.H{"id": id, "token": token})
}

func (s *Server) listDevices(c *gin.Context) {
	rows, err := s.db.Pool.Query(c.Request.Context(), `SELECT d.device_id,d.label,d.last_seen,d.capabilities,
 (SELECT count(*) FROM device_reads j WHERE j.device_id=d.device_id AND j.result_json IS NULL)
 FROM personal_devices d WHERE d.owner_id=$1 AND NOT revoked ORDER BY created_at`, currentUserID(c))
	if err != nil {
		writeErr(c, 503, "Device list unavailable")
		return
	}
	defer rows.Close()
	out := []gin.H{}
	for rows.Next() {
		var id, name string
		var seen, count int64
		var caps []string
		if err = rows.Scan(&id, &name, &seen, &caps, &count); err != nil {
			writeErr(c, 503, "Device list unavailable")
			return
		}
		out = append(out, gin.H{"id": id, "name": name, "lastSeen": seen, "online": seen > nowMillis()-deviceLease.Milliseconds(), "pending": count, "capabilities": caps})
	}
	if rows.Err() != nil {
		writeErr(c, 503, "Device list unavailable")
		return
	}
	c.JSON(200, out)
}

func (s *Server) HasPersonalDevice(ctx context.Context, owner, id string) (bool, error) {
	var ok bool
	err := s.db.Pool.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM personal_devices WHERE owner_id=$1 AND device_id=$2 AND NOT revoked)`, owner, id).Scan(&ok)
	return ok, err
}

func (s *Server) revokeDevice(c *gin.Context) {
	ctx := c.Request.Context()
	tx, err := s.db.Pool.Begin(ctx)
	fail := func() { writeErr(c, 503, "Unable to revoke device") }
	if err != nil {
		fail()
		return
	}
	defer tx.Rollback(ctx)
	id := c.Param("id")
	tag, err := tx.Exec(ctx, `UPDATE personal_devices SET revoked=true WHERE device_id=$1 AND owner_id=$2`, id, currentUserID(c))
	if err != nil {
		fail()
		return
	}
	if tag.RowsAffected() == 0 {
		writeErr(c, 404, "Device unavailable")
		return
	}
	_, err = tx.Exec(ctx, `UPDATE device_reads SET lease='',result_json='{"state":"DENIED","error":"Device revoked"}' WHERE device_id=$1 AND result_json IS NULL`, id)
	if err != nil || tx.Commit(ctx) != nil {
		fail()
		return
	}
	c.Status(204)
}

// Agent Service projects the admitted target and exact Durable intent. Device
// credentials cannot schedule work, select a session, or read other responses.
func (s *Server) dispatchDevice(c *gin.Context) {
	owner := c.GetHeader("X-Managed-Agents-Internal-User")
	if owner == "" || owner != currentUserID(c) {
		writeErr(c, 403, "Internal owner required")
		return
	}
	var in struct {
		DeviceID, SessionID, ExecutionID, TurnID, Action, Path, Tool string
		Arguments                                                    map[string]any
	}
	if c.ShouldBindJSON(&in) != nil || in.DeviceID == "" || in.SessionID == "" || in.ExecutionID == "" || in.TurnID == "" ||
		(in.Action != "start" && in.Action != "query" && in.Action != "cancel") {
		writeErr(c, 400, "Invalid device execution")
		return
	}
	if in.Tool == "" {
		in.Tool = "device_read_file"
	}
	args := "{}"
	if in.Tool != "device_read_file" {
		args = mustJSON(in.Arguments)
	}
	if len(args) > 65536 || len(in.Path) > 512 || strings.ContainsRune(in.Path, 0) || (in.Tool == "device_read_file" && in.Path == "") {
		c.JSON(200, gin.H{"state": "FAILED", "error": "Invalid device file path"})
		return
	}
	ctx := c.Request.Context()
	tx, err := s.db.Pool.Begin(ctx)
	fail := func() { writeErr(c, 503, "Device execution unavailable") }
	if err != nil {
		fail()
		return
	}
	defer tx.Rollback(ctx)
	var active bool
	var caps []string
	err = tx.QueryRow(ctx, `SELECT NOT revoked AND EXISTS(SELECT 1 FROM users WHERE user_id=$2 AND NOT disabled), capabilities FROM personal_devices WHERE device_id=$1 AND owner_id=$2 FOR UPDATE`, in.DeviceID, owner).Scan(&active, &caps)
	if errors.Is(err, pgx.ErrNoRows) {
		c.JSON(200, gin.H{"state": "DENIED", "error": "Device unavailable"})
		return
	}
	if err != nil {
		fail()
		return
	}
	if !slices.Contains(caps, in.Tool) {
		c.JSON(200, gin.H{"state": "DENIED", "error": "Tool not paired"})
		return
	}
	id := deviceDigest(mustJSON([]string{in.DeviceID, in.SessionID, in.ExecutionID}))
	var terminal *string
	if in.Action == "cancel" {
		result := `{"state":"CANCELLED"}`
		terminal = &result
	}
	if !active {
		result := `{"state":"DENIED","error":"Device access revoked"}`
		terminal = &result
	}
	if in.Action != "query" || !active {
		_, err = tx.Exec(ctx, `INSERT INTO device_reads(job_id,device_id,session_id,turn_id,execution_id,file_path,created_at,result_json,tool,arguments) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10) ON CONFLICT DO NOTHING`, id, in.DeviceID, in.SessionID, in.TurnID, in.ExecutionID, in.Path, nowMillis(), terminal, in.Tool, args)
		if err != nil {
			fail()
			return
		}
	}
	var path, turn, tool, arguments string
	if in.Action == "query" {
		if err = expireDeviceActions(ctx, tx, in.DeviceID, nowMillis()); err != nil {
			fail()
			return
		}
	}
	var stored *string
	err = tx.QueryRow(ctx, `SELECT file_path,turn_id,result_json,tool,arguments FROM device_reads WHERE job_id=$1`, id).Scan(&path, &turn, &stored, &tool, &arguments)
	if errors.Is(err, pgx.ErrNoRows) {
		c.JSON(200, gin.H{"state": "NOT_FOUND"})
		return
	}
	if err != nil {
		fail()
		return
	}
	if path != in.Path || turn != in.TurnID || tool != in.Tool || arguments != args {
		writeErr(c, 409, "Execution identity reused")
		return
	}
	if stored == nil && terminal != nil {
		_, err = tx.Exec(ctx, `UPDATE device_reads SET result_json=$1,lease='' WHERE job_id=$2`, *terminal, id)
		if err != nil {
			fail()
			return
		}
		stored = terminal
	}
	if tx.Commit(ctx) != nil {
		fail()
		return
	}
	if stored != nil {
		c.Data(200, "application/json", []byte(*stored))
		return
	}
	c.JSON(200, gin.H{"state": "RUNNING", "handle": id})
}

// Never redeliver a possibly executed side effect. Late workers cannot overwrite this result.
func expireDeviceActions(ctx context.Context, tx pgx.Tx, id string, now int64) error {
	_, err := tx.Exec(ctx, `UPDATE device_reads SET lease='', result_json='{"state":"FAILED","error":"Device lease expired. Verify the outcome before retrying."}' WHERE device_id=$1 AND result_json IS NULL AND lease<>'' AND expires<=$2 AND tool NOT IN ('device_read_file','device_list_files','device_search')`, id, now)
	return err
}

// DeviceHands uses only a scoped device credential, never the user's login.
// Each transaction locks its device first, including cancel, revoke and finish.
func (s *Server) DeviceHands(c *gin.Context) {
	auth := c.GetHeader("Authorization")
	if s.cfg.LocalDev || !strings.HasPrefix(auth, "Bearer hands_") {
		writeErr(c, 401, "Device credential required")
		return
	}
	var in struct {
		Action, JobID, Lease string
		Content              *string
		Error                string
	}
	decoder := json.NewDecoder(http.MaxBytesReader(c.Writer, c.Request.Body, 512<<10))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&in) != nil {
		writeErr(c, 400, "Invalid device request")
		return
	}
	ctx := c.Request.Context()
	tx, err := s.db.Pool.Begin(ctx)
	fail := func() { writeErr(c, 503, "Device connection unavailable") }
	if err != nil {
		fail()
		return
	}
	defer tx.Rollback(ctx)
	var id string
	err = tx.QueryRow(ctx, `SELECT device_id FROM personal_devices d WHERE token_hash=$1 AND NOT revoked AND EXISTS(SELECT 1 FROM users WHERE user_id=d.owner_id AND NOT disabled) FOR UPDATE`, deviceDigest(strings.TrimPrefix(auth, "Bearer "))).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		writeErr(c, 401, "Device credential revoked or invalid")
		return
	}
	if err != nil {
		fail()
		return
	}
	now := nowMillis()
	_, err = tx.Exec(ctx, `UPDATE personal_devices SET last_seen=$2 WHERE device_id=$1 AND last_seen<$2::bigint-5000`, id, now)
	if err != nil {
		fail()
		return
	}
	expires := now + deviceLease.Milliseconds()
	out := gin.H{"ok": true}
	switch in.Action {
	case "claim":
		if err = expireDeviceActions(ctx, tx, id, now); err != nil {
			fail()
			return
		}
		var job, path, tool, args string
		err = tx.QueryRow(ctx, `SELECT job_id,file_path,tool,arguments FROM device_reads WHERE device_id=$1 AND result_json IS NULL AND expires<=$2 ORDER BY created_at,job_id LIMIT 1`, id, now).Scan(&job, &path, &tool, &args)
		if err == nil {
			lease := deviceSecret()
			_, err = tx.Exec(ctx, `UPDATE device_reads SET lease=$1,expires=$2 WHERE job_id=$3`, lease, expires, job)
			if err != nil {
				fail()
				return
			}
			out["job"] = gin.H{"jobId": job, "lease": lease, "expiresAt": expires, "path": path, "tool": tool, "arguments": json.RawMessage(args)}
		} else if !errors.Is(err, pgx.ErrNoRows) {
			fail()
			return
		}
	case "renew", "finish":
		if in.Lease == "" || in.JobID == "" {
			writeErr(c, 400, "Lease required")
			return
		}
		var stored *string
		var deadline int64
		err = tx.QueryRow(ctx, `SELECT expires,result_json FROM device_reads WHERE job_id=$1 AND device_id=$2 AND lease=$3`, in.JobID, id, in.Lease).Scan(&deadline, &stored)
		if errors.Is(err, pgx.ErrNoRows) || err == nil && stored == nil && deadline <= now {
			writeErr(c, 409, "Lease is no longer current")
			return
		}
		if err != nil {
			fail()
			return
		}
		if in.Action == "renew" {
			if stored != nil {
				writeErr(c, 409, "Execution has ended")
				return
			}
			_, err = tx.Exec(ctx, `UPDATE device_reads SET expires=$1 WHERE job_id=$2`, expires, in.JobID)
			out["expiresAt"] = expires
		} else {
			var receipt string
			if in.Content != nil && in.Error == "" && len(*in.Content) <= 65536 && !strings.ContainsRune(*in.Content, 0) {
				receipt = mustJSON(gin.H{"state": "SUCCEEDED", "result": gin.H{"content": *in.Content}})
			} else if in.Content == nil && in.Error != "" && len(in.Error) <= 256 {
				receipt = mustJSON(gin.H{"state": "FAILED", "error": in.Error})
			} else {
				writeErr(c, 400, "Expected text up to 64 KiB or an error")
				return
			}
			if stored != nil {
				if *stored != receipt {
					writeErr(c, 409, "A different result was already accepted")
					return
				}
			} else {
				_, err = tx.Exec(ctx, `UPDATE device_reads SET result_json=$1 WHERE job_id=$2`, receipt, in.JobID)
			}
		}
		if err != nil {
			fail()
			return
		}
	default:
		writeErr(c, 400, "Unknown device operation")
		return
	}
	if tx.Commit(ctx) != nil {
		fail()
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(200, out)
}
