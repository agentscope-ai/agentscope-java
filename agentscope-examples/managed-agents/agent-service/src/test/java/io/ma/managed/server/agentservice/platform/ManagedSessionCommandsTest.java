/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.ma.managed.server.agentservice.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.agentservice.execution.agentscope.AgentScopeExecution;
import io.ma.managed.server.agentservice.execution.agentscope.ManagedAdmissions;
import io.ma.managed.server.durable.ManagedAccess;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.web.auth.JwtService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;

class ManagedSessionCommandsTest extends ManagedUserApiTestBase {
    @TempDir Path directory;

    @ParameterizedTest
    @CsvSource({
        "read,'',false",
        "invoke,submit steer convertQueuedToSteer inject resume signal withdraw,false",
        "approve,respond respondTask,false",
        "cancel,cancel,false",
        "interact,'',true"
    })
    void privateCapabilitiesFollowHumanAndCredentialScopes(
            String scope, String expectedCommands, boolean canInteract) {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("private.db"))) {
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var profile = ManagedDurablePlatformTest.profile("private");
            var policy = (ObjectNode) ManagedDurablePlatformTest.policy();
            var scopes = scope.equals("read") ? List.of("read") : List.of("read", scope);
            ((ObjectNode) policy.required("humans")).set("member", DurableJson.value(scopes));
            String digest = "f".repeat(64);
            policy.set(
                    "credentials",
                    DurableJson.value(List.of(Map.of("hash", digest, "scopes", scopes))));
            profiles.admit(profile, policy);
            var sessions =
                    new ManagedSessions(null, records, profiles, null, null, null, null, null);
            var actors =
                    List.of(
                            Map.of("user", "member", "internal", false, "key_hash", ""),
                            Map.of("user", "owner", "internal", false, "key_hash", digest));
            for (var actor : actors) {
                var capabilities =
                        DurableJson.value(
                                sessions.request(
                                        profile.session().key(),
                                        DurableJson.value(actor),
                                        "capabilities",
                                        DurableJson.value(Map.of()),
                                        "caps"));
                assertEquals(
                        DurableJson.value(
                                expectedCommands.isEmpty()
                                        ? List.of()
                                        : List.of(expectedCommands.split(" "))),
                        capabilities.required("commands"));
                for (String flag : List.of("files", "restore", "fork", "budget"))
                    assertEquals(canInteract, capabilities.required(flag).booleanValue(), flag);
                for (String flag : List.of("checkpoints", "artifacts"))
                    assertEquals(true, capabilities.required(flag).booleanValue(), flag);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "owner,read,false,''",
        "contributor,read,false,''",
        "owner,read invoke,false,submit steer steerTask retryTask",
        "owner,read cancel,false,cancel cancelTask",
        "owner,read approve,false,respond respondTask teamAudit reauthorizeTask reconcileTask",
        "approver,read,true,''",
        "approver,read approve,true,teamAudit",
        "contributor,read invoke approve cancel,false,submit steer steerTask",
        "approver,read invoke approve cancel,false,respond respondTask teamAudit reauthorizeTask"
                + " reconcileTask",
        "viewer,read invoke approve cancel,false,''"
    })
    void sharedTeamCommandsRespectOwnerScopesAndParticipantRole(
            String role, String ownerScopes, boolean archived, String expectedCommands) {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("shared.db"))) {
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var profile = ManagedDurablePlatformTest.profile("shared", true, true);
            var policy =
                    ((ObjectNode) ManagedDurablePlatformTest.policy()).put("collaborative", true);
            ((ObjectNode) policy.required("humans"))
                    .set("owner", DurableJson.value(List.of(ownerScopes.split(" "))));
            profiles.admit(profile, policy);
            boolean owner = role.equals("owner");
            records.transaction(
                    SessionSharing.scope(profile),
                    tx -> {
                        if (archived) tx.put("platform:lifecycle", DurableJson.value("archived"));
                        if (!owner)
                            tx.put(
                                    ManagedAccess.MEMBERS,
                                    DurableJson.value(
                                            Map.of(
                                                    "member",
                                                    Map.of(
                                                            "user",
                                                            "member",
                                                            "role",
                                                            role,
                                                            "grant",
                                                            "g",
                                                            "expiresAt",
                                                            tx.now() + 120000))));
                        return null;
                    });
            var actor =
                    owner
                            ? ManagedDurablePlatformTest.ACTOR
                            : DurableJson.value(
                                    Map.of(
                                            "user",
                                            "member",
                                            "internal",
                                            false,
                                            "key_hash",
                                            "",
                                            "grant",
                                            "g"));
            var sessions =
                    new ManagedSessions(null, records, profiles, null, null, null, null, null);
            var key = profile.session().key();
            var empty = DurableJson.value(Map.of());
            var caps =
                    DurableJson.value(sessions.request(key, actor, "capabilities", empty, "caps"));
            List<String> expected =
                    expectedCommands.isEmpty() ? List.of() : List.of(expectedCommands.split(" "));
            assertEquals(DurableJson.value(expected), caps.required("commands"));
            if (expected.contains("teamAudit"))
                assertEquals(List.of(), sessions.request(key, actor, "teamAudit", empty, "audit"));
            else
                assertThrows(
                        SecurityException.class,
                        () -> sessions.request(key, actor, "teamAudit", empty, "audit"));
        }
    }

    @ParameterizedTest
    @CsvSource({
        "private,owner,false,false,false",
        "private,owner,true,false,true",
        "private,owner,true,true,false",
        "shared,approver,true,false,true",
        "team,approver,false,false,false",
        "team,approver,true,false,true",
        "team,approver,true,true,false",
        "team,viewer,true,false,false"
    })
    void inboxAndCapabilitiesUseCurrentApprovalAuthority(
            String mode, String role, boolean ownerCanApprove, boolean archived, boolean expected) {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("inbox.db"))) {
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            boolean shared = !mode.equals("private");
            var profile = ManagedDurablePlatformTest.profile("inbox", shared, mode.equals("team"));
            var key = profile.session().key();
            var policy =
                    ((ObjectNode) ManagedDurablePlatformTest.policy()).put("collaborative", shared);
            if (!ownerCanApprove)
                ((ObjectNode) policy.required("humans"))
                        .set("owner", DurableJson.value(List.of("read")));
            profiles.admit(profile, policy);
            String user = shared ? "member" : "owner";
            records.transaction(
                    key.storageKey(),
                    tx -> {
                        if (archived)
                            tx.scope(ManagedTasks.scope(key))
                                    .put("platform:lifecycle", DurableJson.value("archived"));
                        if (shared)
                            tx.scope(ManagedTasks.scope(key))
                                    .put(
                                            ManagedAccess.MEMBERS,
                                            DurableJson.value(
                                                    Map.of(
                                                            user,
                                                            Map.of(
                                                                    "user",
                                                                    user,
                                                                    "role",
                                                                    role,
                                                                    "grant",
                                                                    "g",
                                                                    "expiresAt",
                                                                    tx.now() + 120000))));
                        ManagedInbox.register(tx, profile);
                        var inbox = tx.scope(ManagedInbox.scope(user));
                        for (String task : List.of("root", "child")) {
                            var event =
                                    Map.of(
                                            "id",
                                            task,
                                            "sessionId",
                                            key.sessionId(),
                                            "taskId",
                                            task.equals("root") ? key.sessionId() : "child-inbox",
                                            "interactionId",
                                            "approval");
                            inbox.put("event:0:" + task, DurableJson.value(event));
                        }
                        inbox.put(
                                "event:1:done",
                                DurableJson.value(
                                        Map.of("id", "done", "sessionId", key.sessionId())));
                        return null;
                    });
            var jwt = new JwtService("fixture-signing-secret-of-at-least-thirty-two-bytes");
            var control = mock(ManagedControlPlane.class);
            when(control.account(eq("userId"), eq(user), any()))
                    .thenReturn(DurableJson.value(Map.of("username", user)));
            var sessions =
                    new ManagedSessions(null, records, profiles, null, null, control, jwt, null);
            var headers = new HttpHeaders();
            headers.setBearerAuth(jwt.generate(user, user, List.of()));
            var caps =
                    DurableJson.value(
                            sessions.request(
                                    key,
                                    sessions.actor(key, headers),
                                    "capabilities",
                                    DurableJson.value(Map.of()),
                                    "caps"));
            var commands = DurableJson.convert(caps.required("commands"), List.class);
            assertEquals(expected, commands.contains("respond"));
            boolean childExpected = expected && !mode.equals("shared");
            assertEquals(childExpected, commands.contains("respondTask"));
            var rows =
                    DurableJson.value(
                                    sessions.inbox(
                                            headers, DurableJson.value(Map.of("view", "tasks"))))
                            .required("items");
            if (archived) {
                assertEquals(0, rows.size());
                return;
            }
            assertEquals(3, rows.size());
            assertEquals("child", rows.required(0).required("id").asText());
            assertEquals(childExpected, rows.required(0).required("canRespond").booleanValue());
            assertEquals(expected, rows.required(1).required("canRespond").booleanValue());
            assertEquals(false, rows.required(2).required("canRespond").booleanValue());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void budgetCapabilityMatchesSessionAccess(boolean collaborative) {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("budget.db"))) {
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var profile = ManagedDurablePlatformTest.profile("budget", collaborative);
            var policy = (ObjectNode) ManagedDurablePlatformTest.policy();
            profiles.admit(profile, policy.put("collaborative", collaborative));
            var sessions =
                    new ManagedSessions(null, records, profiles, null, null, null, null, null);
            var key = profile.session().key();
            var actor = ManagedDurablePlatformTest.ACTOR;
            var empty = DurableJson.value(Map.of());
            var capabilities =
                    DurableJson.value(sessions.request(key, actor, "capabilities", empty, "caps"));
            assertEquals(DurableJson.value(!collaborative), capabilities.required("budget"));
            var update = DurableJson.value(Map.of("expectedRevision", 0, "maxModelCalls", 12));
            if (collaborative) {
                assertThrows(
                        SecurityException.class,
                        () -> sessions.request(key, actor, "budget", empty, "read"));
                assertThrows(
                        SecurityException.class,
                        () -> sessions.request(key, actor, "budget.set", update, "set"));
            } else {
                sessions.request(key, actor, "budget.set", update, "set");
                var budget =
                        DurableJson.value(sessions.request(key, actor, "budget", empty, "read"));
                assertEquals(12, budget.required("maxModelCalls").asInt());
            }
        }
    }

    @Test
    void publishedResourceWithoutASessionSurvivesRetriesAndRevocation() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("revision.db"))) {
            var objects = new RecordObjectStore(records);
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var runtime =
                    userRuntime(
                            new TransactionalSessionBackend(
                                    records, objects, ManagedAdmissions.policy()),
                            profiles);
            var jwt = new JwtService("fixture-signing-secret-of-at-least-thirty-two-bytes");
            var control = mock(ManagedControlPlane.class);
            var initial = ManagedDurablePlatformTest.profile("template");
            var definitions =
                    spy(
                            new ManagedDefinitions(
                                    DurableJson.value(Map.of("fixture", initial.model())), null));
            var sessions =
                    new ManagedSessions(
                            new AgentScopeExecution(runtime),
                            records,
                            profiles,
                            new ManagedAdmissions(records, runtime, profiles),
                            definitions,
                            control,
                            jwt,
                            objects);
            String agent = "00000000-0000-0000-0000-000000000001";
            var resolved = (ObjectNode) initial.resolved().deepCopy();
            ((ObjectNode) resolved.required("session"))
                    .put("agentId", agent)
                    .put("agentVersion", 1);
            var template =
                    new ManagedProfile(
                            initial.session(),
                            initial.tenant(),
                            initial.namespace(),
                            initial.owner(),
                            resolved,
                            initial.model(),
                            initial.tools());
            var policy =
                    ((ObjectNode) ManagedDurablePlatformTest.policy())
                            .put("issued_at", 1)
                            .put("revision_policy", true);
            var view = Map.of("agentId", agent, "agentVersion", 1);
            var projection =
                    DurableJson.value(
                            Map.of(
                                    "principal",
                                    "platform-user:owner",
                                    "view",
                                    view,
                                    "resolved",
                                    resolved,
                                    "policy",
                                    policy));
            when(control.published(any(), eq(false), eq(false))).thenReturn(projection);
            doReturn(template).when(definitions).freeze(any(), any(), any(), any());
            var change =
                    DurableJson.value(
                            List.of(
                                    Map.of(
                                            "payload",
                                            Map.of(
                                                    "kind",
                                                    "release",
                                                    "owner",
                                                    "owner",
                                                    "agent",
                                                    agent,
                                                    "version",
                                                    1,
                                                    "revision",
                                                    1))));
            sessions.revisions.notifyRelease(change);
            sessions.revisions.reconcile();
            sessions.revisions.notifyRelease(change);
            assertEquals(0, records.ready(ManagedRevisions.QUEUE, 10).size());
            assertEquals(0, profiles.sessions("", 10).size());

            var headers = new HttpHeaders();
            headers.setBearerAuth(jwt.generate("owner", "owner", List.of("user")));
            var body = DurableJson.value(Map.of("agent", agent, "title", "A"));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            sessions.create(
                                    DurableJson.value(Map.of("agent", agent, "model", "unknown")),
                                    headers,
                                    "invalid"));
            var first = DurableJson.value(sessions.create(body, headers, "r1"));
            assertEquals("fixture", first.path("model").path("id").asText());
            var id = first.required("id").asText();
            assertEquals(
                    id,
                    profiles.get(profiles.key(id)).resolved().path("session").path("id").asText());
            var created = records.ready(SessionIndex.QUEUE, 2).get(0);
            assertEquals(1, created.value().path("revision").asLong());
            sessions.request(
                    profiles.key(id),
                    ManagedDurablePlatformTest.ACTOR,
                    "metadata",
                    DurableJson.value(Map.of("title", "Revised")),
                    "rename");
            SessionIndex.acknowledge(records, created);
            var renamed = records.ready(SessionIndex.QUEUE, 2).get(0);
            assertEquals("Revised", renamed.value().path("title").asText());
            assertEquals(2, renamed.value().path("revision").asLong());
            SessionIndex.acknowledge(records, renamed);
            assertEquals(0, records.ready(SessionIndex.QUEUE, 2).size());
            assertEquals(
                    id,
                    DurableJson.value(sessions.create(body, headers, "r1")).path("id").asText());
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(
                                    DurableException.class,
                                    () -> sessions.create(DurableJson.value(view), headers, "r1"))
                            .code());
            new PlatformDirectory(records)
                    .apply(
                            DurableJson.value(
                                    List.of(
                                            Map.of(
                                                    "payload",
                                                    policy.deepCopy()
                                                            .put("kind", "policy")
                                                            .put("issued_at", 2)
                                                            .put("enabled", false)))));
            assertThrows(SecurityException.class, () -> sessions.create(body, headers, "r2"));
            assertEquals(1, profiles.sessions("", 10).size());
            verify(control, never()).resolveRevision(any(), any());
        }
    }

    @Test
    void privateBindingHasAnImmutableTenantAndTarget() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("binding.db"))) {
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var sessions =
                    new ManagedSessions(
                            null,
                            records,
                            profiles,
                            null,
                            null,
                            null,
                            null,
                            new RecordObjectStore(records));
            String id = "00000000-0000-0000-0000-000000000003";
            var request =
                    (ObjectNode)
                            DurableJson.value(
                                    Map.of(
                                            "context",
                                            Map.of("tenant", "t", "sessionId", id),
                                            "binding",
                                            Map.of(
                                                    "id",
                                                    id,
                                                    "tenant",
                                                    "t",
                                                    "namespace",
                                                    "n",
                                                    "runtimeOwner",
                                                    "dataplane",
                                                    "contract",
                                                    Map.of("version", 3))));
            sessions.binding(request);
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(DurableException.class, () -> sessions.binding(request)).code());
            request.remove("binding");
            assertEquals(3, sessions.binding(request).path("contract").path("version").asInt());
            ((ObjectNode) request.required("context")).put("tenant", "other");
            assertThrows(SecurityException.class, () -> sessions.binding(request));
        }
    }

    @Test
    void archiveCanBeReactivatedButDeletionIsTerminal() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("lifecycle.db"))) {
            var backend =
                    new TransactionalSessionBackend(
                            records, new RecordObjectStore(records), ManagedAdmissions.policy());
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var userRuntime = userRuntime(backend, profiles);
            var profile = ManagedDurablePlatformTest.profile("lifecycle");
            profiles.admit(profile, ManagedDurablePlatformTest.policy());
            userRuntime.createSession(profile.session().key(), profile.binding().harness());
            var sessions =
                    new ManagedSessions(
                            new AgentScopeExecution(userRuntime),
                            records,
                            profiles,
                            new ManagedAdmissions(records, userRuntime, profiles),
                            mock(ManagedDefinitions.class),
                            mock(ManagedControlPlane.class),
                            new JwtService("fixture-signing-secret-of-at-least-thirty-two-bytes"),
                            new RecordObjectStore(records));
            var key = profile.session().key();
            sessions.request(
                    key,
                    ManagedDurablePlatformTest.ACTOR,
                    "lifecycle",
                    DurableJson.value(Map.of("state", "archived")),
                    "archive");
            assertThrows(
                    SecurityException.class,
                    () ->
                            sessions.request(
                                    key,
                                    ManagedDurablePlatformTest.ACTOR,
                                    "submit",
                                    DurableJson.value(Map.of("input", "blocked")),
                                    "submit"));
            var active =
                    DurableJson.value(
                            sessions.request(
                                    key,
                                    ManagedDurablePlatformTest.ACTOR,
                                    "lifecycle",
                                    DurableJson.value(Map.of("state", "active")),
                                    "activate"));
            assertEquals("active", active.path("lifecycle").asText());
            var deletion = DurableJson.value(Map.of("state", "deleted"));
            sessions.request(
                    key, ManagedDurablePlatformTest.ACTOR, "lifecycle", deletion, "delete");
            sessions.request(
                    key, ManagedDurablePlatformTest.ACTOR, "lifecycle", deletion, "delete");
            assertThrows(
                    DurableException.class,
                    () ->
                            sessions.request(
                                    key,
                                    ManagedDurablePlatformTest.ACTOR,
                                    "lifecycle",
                                    DurableJson.value(Map.of("state", "active")),
                                    "resurrect"));
        }
    }

    @Test
    void lostApprovalResponseCanBeRetriedAfterTheRunHasConsumedIt() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("commands.db"))) {
            var backend =
                    spy(
                            new TransactionalSessionBackend(
                                    records,
                                    new RecordObjectStore(records),
                                    ManagedAdmissions.policy()));
            var profiles = new ManagedProfileStore(records, ManagedDurablePlatformTest.crypto());
            var userRuntime = userRuntime(backend, profiles);
            var profile = ManagedDurablePlatformTest.profile("commands");
            var key = profile.session().key();
            profiles.admit(profile, ManagedDurablePlatformTest.policy());
            userRuntime.createSession(profile.session().key(), profile.binding().harness());
            var admissions = new ManagedAdmissions(records, userRuntime, profiles);
            var receipt =
                    admissions.submit(
                            key,
                            "submit",
                            DurableJson.value("question"),
                            ManagedDurablePlatformTest.ACTOR,
                            4);
            var lease =
                    backend.claim(new ThreadKey(key, "main"), "brain", Duration.ofSeconds(30))
                            .orElseThrow();
            var frame = backend.frame(lease);
            backend.commit(
                    lease,
                    new Commit(
                            "wait",
                            frame.turn().revision(),
                            frame.checkpoint(),
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(
                                    new EventInput(
                                            "confirmation",
                                            "interaction.requested",
                                            DurableJson.value(
                                                    Map.of(
                                                            "id",
                                                            DurableJson.hash(
                                                                    List.of(
                                                                            receipt.runId(),
                                                                            "call")),
                                                            "requestId",
                                                            "call",
                                                            "threadId",
                                                            "main",
                                                            "turnId",
                                                            receipt.runId(),
                                                            "key",
                                                            "interaction:call",
                                                            "kind",
                                                            "confirmation",
                                                            "status",
                                                            "pending",
                                                            "automatic",
                                                            false)))),
                            TurnStatus.WAITING,
                            new WaitCondition("interaction:call", 0),
                            null,
                            null,
                            null));
            var sessions =
                    new ManagedSessions(
                            new AgentScopeExecution(userRuntime),
                            records,
                            profiles,
                            admissions,
                            mock(ManagedDefinitions.class),
                            mock(ManagedControlPlane.class),
                            new JwtService("fixture-signing-secret-of-at-least-thirty-two-bytes"),
                            new RecordObjectStore(records));
            var lost = new AtomicBoolean(true);
            doAnswer(
                            call -> {
                                var result = call.callRealMethod();
                                if (lost.getAndSet(false))
                                    throw new DurableException(
                                            DurableException.Code.UNAVAILABLE, "lost reply");
                                return result;
                            })
                    .when(backend)
                    .control(any(), any());
            var answer =
                    DurableJson.value(
                            Map.of(
                                    "runId",
                                    receipt.runId(),
                                    "interactionId",
                                    DurableJson.hash(List.of(receipt.runId(), "call")),
                                    "response",
                                    true));
            var tasks = new ManagedTasks(new AgentScopeExecution(userRuntime), records);
            assertEquals(1, tasks.tree(key, receipt.runId()).pending());
            assertThrows(
                    DurableException.class,
                    () ->
                            sessions.request(
                                    key,
                                    ManagedDurablePlatformTest.ACTOR,
                                    "respond",
                                    answer,
                                    "approval"));
            assertEquals(0, tasks.tree(key, receipt.runId()).pending());
            var next =
                    backend.claim(new ThreadKey(key, "main"), "recovered", Duration.ofSeconds(30))
                            .orElseThrow();
            var current = backend.frame(next);
            backend.commit(
                    next,
                    new Commit(
                            "finish",
                            current.turn().revision(),
                            current.checkpoint(),
                            List.of(),
                            List.of(),
                            List.of("approval"),
                            List.of(),
                            TurnStatus.SUCCEEDED,
                            null,
                            DurableJson.value("done"),
                            null,
                            null));
            sessions.request(key, ManagedDurablePlatformTest.ACTOR, "respond", answer, "approval");
            var status =
                    DurableJson.value(
                            sessions.request(
                                    key,
                                    ManagedDurablePlatformTest.ACTOR,
                                    "receipt",
                                    DurableJson.value(Map.of("requestId", "approval")),
                                    "read"));
            assertEquals("applied", status.path("status").asText());
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(
                                    DurableException.class,
                                    () ->
                                            sessions.request(
                                                    key,
                                                    ManagedDurablePlatformTest.ACTOR,
                                                    "cancel",
                                                    DurableJson.value(
                                                            Map.of("runId", receipt.runId())),
                                                    "approval"))
                            .code());
        }
    }
}
