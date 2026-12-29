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
package io.agentscope.harness.agent.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionEngine;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

/**
 * Leaving plan mode is a mandatory per-call approval: a matching ALLOW rule (remembered consent)
 * must never suppress the plan-exit prompt.
 */
class PlanExitMandatoryApprovalTest {

    @Test
    void planExitStillPromptsWithMatchingAllowRule() {
        // checkPermissions does not touch the manager, so null is safe here.
        PlanModeTools.PlanExitTool tool = new PlanModeTools.PlanExitTool(null);
        PermissionEngine engine =
                new PermissionEngine(
                        PermissionContextState.builder().mode(PermissionMode.BYPASS).build());
        engine.addRule(
                new PermissionRule(
                        PlanModeTools.PLAN_EXIT, null, PermissionBehavior.ALLOW, "test"));

        StepVerifier.create(engine.checkPermission(tool, Map.of()))
                .assertNext(
                        decision -> {
                            assertEquals(PermissionBehavior.ASK, decision.getBehavior());
                            assertTrue(decision.isMandatoryApproval());
                        })
                .verifyComplete();
    }
}
