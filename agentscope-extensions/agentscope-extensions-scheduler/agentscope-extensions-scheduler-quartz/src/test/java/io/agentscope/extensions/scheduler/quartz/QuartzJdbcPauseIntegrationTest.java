/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.scheduler.quartz;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import io.agentscope.extensions.scheduler.config.RuntimeAgentConfig;
import io.agentscope.extensions.scheduler.config.ScheduleConfig;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quartz.JobPersistenceException;
import org.quartz.Scheduler;
import org.quartz.Trigger.TriggerState;
import org.quartz.TriggerBuilder;
import org.quartz.TriggerKey;
import org.quartz.impl.StdSchedulerFactory;
import org.quartz.impl.jdbcjobstore.StdJDBCDelegate;
import org.quartz.impl.matchers.GroupMatcher;
import org.quartz.spi.OperableTrigger;
import org.quartz.utils.ConnectionProvider;
import org.quartz.utils.DBConnectionManager;

@Timeout(20)
class QuartzJdbcPauseIntegrationTest {

    private Scheduler quartz;
    private QuartzAgentScheduler scheduler;

    @BeforeEach
    void setUp() throws Exception {
        String id = "jdbc-pause-" + UUID.randomUUID();
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + id + ";DB_CLOSE_DELAY=-1");
        try (var connection = source.getConnection();
                var schema =
                        new InputStreamReader(
                                StdJDBCDelegate.class.getResourceAsStream("tables_h2.sql"),
                                StandardCharsets.UTF_8)) {
            RunScript.execute(connection, schema);
        }
        DBConnectionManager.getInstance()
                .addConnectionProvider(
                        id,
                        new ConnectionProvider() {
                            public Connection getConnection() throws SQLException {
                                return source.getConnection();
                            }

                            public void initialize() {}

                            public void shutdown() throws SQLException {
                                try (var connection = source.getConnection();
                                        var statement = connection.createStatement()) {
                                    statement.execute("SHUTDOWN");
                                }
                            }
                        });
        var properties = new Properties();
        properties.setProperty("org.quartz.scheduler.instanceName", id);
        properties.setProperty("org.quartz.threadPool.threadCount", "2");
        properties.setProperty(
                "org.quartz.jobStore.class", "org.quartz.impl.jdbcjobstore.JobStoreTX");
        properties.setProperty("org.quartz.jobStore.dataSource", id);
        properties.setProperty(
                "org.quartz.jobStore.driverDelegateClass", RotatingDelegate.class.getName());
        quartz = new StdSchedulerFactory(properties).getScheduler();
        scheduler = controller(quartz);
    }

    @AfterEach
    void tearDown() {
        RotatingDelegate.beforeSelect.remove();
        if (scheduler != null) scheduler.shutdown(false);
    }

    @Test
    void pauseSurvivesTheJdbcTriggerKeysAndDetailsRotation() throws Exception {
        var task = schedule();
        var previous = quartz.getTriggersOfJob(task.getJobKey()).get(0).getKey();
        var successor = TriggerKey.triggerKey("successor", previous.getGroup());
        var rotated = new AtomicBoolean();
        var rotate =
                (SqlAction)
                        () -> {
                            if (rotated.compareAndSet(false, true)) {
                                assertNotNull(
                                        quartz.rescheduleJob(
                                                previous,
                                                TriggerBuilder.newTrigger()
                                                        .withIdentity(successor)
                                                        .forJob(task.getJobKey())
                                                        .build()));
                            }
                        };
        // StdJDBCDelegate reads keys first. Replace the old key before its detail is read.
        RotatingDelegate.beforeSelect.set(rotate);
        assertTrue(scheduler.pause(task.getName()));
        // A controller may avoid enumeration entirely; a later replacement must still inherit
        // pause.
        rotate.run();
        RotatingDelegate.beforeSelect.remove();
        assertTrue(quartz.getPausedTriggerGroups().contains(successor.getGroup()));
        assertEquals(TriggerState.PAUSED, quartz.getTriggerState(successor));
        assertTrue(scheduler.resume(task.getName()));
        assertEquals(TriggerState.NORMAL, quartz.getTriggerState(successor));
    }

    @Test
    void durableRegistrationWithoutATriggerRetainsItsPause() throws Exception {
        var task = schedule();
        var previous = quartz.getTriggersOfJob(task.getJobKey()).get(0).getKey();
        assertTrue(quartz.unscheduleJob(previous));
        assertTrue(quartz.checkExists(task.getJobKey()));
        assertTrue(scheduler.pause(task.getName()));
        var successor = TriggerKey.triggerKey("successor", previous.getGroup());
        quartz.scheduleJob(
                TriggerBuilder.newTrigger()
                        .withIdentity(successor)
                        .forJob(task.getJobKey())
                        .build());
        assertEquals(TriggerState.PAUSED, quartz.getTriggerState(successor));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void externallyRemovedRegistrationDoesNotKeepAPauseMarker(boolean replaced) throws Exception {
        var task = schedule();
        String group = task.fixedDelayGroup();
        var replacement =
                quartz.getJobDetail(task.getJobKey())
                        .getJobBuilder()
                        .usingJobData("fixedDelayTriggerGroup", group + "-replacement")
                        .build();
        var shared = mock(Scheduler.class, delegatesTo(quartz));
        doAnswer(
                        call -> {
                            quartz.pauseTriggers(call.getArgument(0));
                            assertTrue(quartz.deleteJob(task.getJobKey()));
                            if (replaced) {
                                quartz.addJob(replacement, false);
                                quartz.pauseTriggers(
                                        GroupMatcher.triggerGroupEquals(group + "-replacement"));
                            }
                            return null;
                        })
                .when(shared)
                .pauseTriggers(GroupMatcher.triggerGroupEquals(group));
        var controller = controller(shared);
        try {
            assertTrue(controller.pause(task.getName()));
            assertFalse(quartz.getPausedTriggerGroups().contains(group));
            assertEquals(
                    replaced, quartz.getPausedTriggerGroups().contains(group + "-replacement"));
        } finally {
            controller.shutdown(false);
        }
    }

    private QuartzScheduleAgentTask schedule() {
        return (QuartzScheduleAgentTask)
                scheduler.schedule(
                        RuntimeAgentConfig.builder()
                                .name("task")
                                .modelConfig(new StubModelConfig())
                                .sysPrompt("test")
                                .build(),
                        ScheduleConfig.builder().fixedDelay(200L).build());
    }

    private QuartzAgentScheduler controller(Scheduler shared) {
        return QuartzAgentScheduler.builder()
                .scheduler(shared)
                .schedulerId(UUID.randomUUID().toString())
                .autoStart(false)
                .build();
    }

    @FunctionalInterface
    private interface SqlAction {
        void run() throws Exception;
    }

    public static class RotatingDelegate extends StdJDBCDelegate {
        private static final ThreadLocal<SqlAction> beforeSelect = new ThreadLocal<>();

        @Override
        public OperableTrigger selectTrigger(Connection connection, TriggerKey key)
                throws SQLException, ClassNotFoundException, IOException, JobPersistenceException {
            var action = beforeSelect.get();
            beforeSelect.remove();
            if (action != null) {
                try {
                    action.run();
                } catch (Exception e) {
                    throw new SQLException("Could not rotate the trigger", e);
                }
            }
            return super.selectTrigger(connection, key);
        }
    }
}
