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
package io.agentscope.harness.agent;

import static io.agentscope.core.message.ToolResultState.ERROR;
import static io.agentscope.core.message.ToolResultState.SUCCESS;
import static io.agentscope.harness.agent.AgentFsProbeSupport.RT;
import static io.agentscope.harness.agent.AgentFsProbeSupport.build;
import static io.agentscope.harness.agent.AgentFsProbeSupport.shell;
import static io.agentscope.harness.agent.AgentFsProbeSupport.shellOutput;
import static io.agentscope.harness.agent.AgentFsProbeSupport.text;
import static io.agentscope.harness.agent.AgentFsProbeSupport.tool;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.tool.FilesystemTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Probes the six file tools against a real host-shell backend. JDK files and {@code sh -c} are the
 * ground truth: anything the tools report must agree with what actually sits on disk / what the
 * shell sees.
 */
class AgentFsToolsShellProfileProbeTest {

    @TempDir Path workspace;

    @Test
    void allSixToolsAgreeWithJdkAndShell() throws Exception {
        LocalFilesystemWithShell primary = new LocalFilesystemWithShell(workspace);
        HarnessAgent agent = build(workspace, primary, Map.of());
        assertSame(primary, agent.workspaceFilesystem());
        FilesystemTool tools = tool(agent);

        // write_file -> JDK + shell
        ToolResultBlock written = tools.writeFile(RT, "notes/a.txt", "alpha\nbeta\ngamma\n");
        assertEquals(SUCCESS, written.getState(), text(written));
        assertEquals("alpha\nbeta\ngamma\n", Files.readString(workspace.resolve("notes/a.txt")));
        assertTrue(shellOutput(primary, "cat notes/a.txt").contains("alpha\nbeta\ngamma"));

        // read_file offset/limit -> selected lines only
        assertEquals("beta", text(tools.readFile(RT, "notes/a.txt", 1, 1)));
        assertEquals("alpha\nbeta", text(tools.readFile(RT, "notes/a.txt", 0, 2)));

        // edit_file -> JDK + shell
        ToolResultBlock edited = tools.editFile(RT, "notes/a.txt", "beta", "BETA", false);
        assertEquals(SUCCESS, edited.getState(), text(edited));
        assertEquals("alpha\nBETA\ngamma\n", Files.readString(workspace.resolve("notes/a.txt")));
        assertTrue(shellOutput(primary, "grep -n BETA notes/a.txt").contains("2:BETA"));

        // shell writes, tools read + replaceAll
        assertEquals(0, shell(primary, "printf 'x x x\\n' > notes/b.txt").exitCode());
        ToolResultBlock replaced = tools.editFile(RT, "notes/b.txt", "x", "y", true);
        assertEquals(SUCCESS, replaced.getState(), text(replaced));
        assertTrue(text(replaced).contains("3 replacement"));
        assertEquals("y y y\n", Files.readString(workspace.resolve("notes/b.txt")));

        // grep_files with name glob
        String grep = text(tools.grepFiles(RT, "BETA", ".", "*.txt"));
        assertTrue(grep.contains("notes/a.txt:2:BETA"), grep);
        assertFalse(grep.contains("b.txt"), "glob=*.txt must filter b.txt out: " + grep);

        // glob_files
        String glob = text(tools.globFiles(RT, "**/*.txt", "."));
        assertTrue(glob.contains("notes/a.txt"), glob);
        assertTrue(glob.contains("notes/b.txt"), glob);

        // list_files
        String rootList = text(tools.listFiles(RT, "."));
        assertTrue(rootList.contains("notes"), rootList);
        String dirList = text(tools.listFiles(RT, "notes"));
        assertTrue(dirList.contains("a.txt") && dirList.contains("b.txt"), dirList);
        assertFalse(
                dirList.contains("notes/"),
                "list_files must name entries relative to the listed directory: " + dirList);
    }

    @Test
    void pathSpellingsMatchShellAndJdk() throws Exception {
        LocalFilesystemWithShell primary = new LocalFilesystemWithShell(workspace);
        HarnessAgent agent = build(workspace, primary, Map.of());
        FilesystemTool tools = tool(agent);
        Files.writeString(workspace.resolve("p.txt"), "payload");

        String absolute = workspace.resolve("p.txt").toAbsolutePath().toString();
        for (String spelling : List.of("p.txt", "./p.txt", absolute)) {
            assertEquals(
                    "payload",
                    text(tools.readFile(RT, spelling, null, null)),
                    "read spelling: " + spelling);
        }
        // Workspace root by every spelling the shell also accepts.
        for (String root : List.of(".", "./", workspace.toAbsolutePath().toString())) {
            assertTrue(text(tools.listFiles(RT, root)).contains("p.txt"), "root spelling: " + root);
        }
        assertTrue(shellOutput(primary, "ls -A .").contains("p.txt"));

        // Nonexistent file / directory and a file where a directory is expected.
        ToolResultBlock missing = tools.readFile(RT, "missing.txt", null, null);
        assertEquals(ERROR, missing.getState(), text(missing));
        assertFalse(shell(primary, "cat missing.txt").isSuccess());
        assertEquals(ERROR, tools.listFiles(RT, "missing-dir").getState());
        assertEquals(ERROR, tools.listFiles(RT, "p.txt").getState());
        assertEquals(
                "No matching files found", text(tools.globFiles(RT, "**/*.xyz", "missing-dir")));
        assertEquals("No matches found", text(tools.grepFiles(RT, "payload", "missing-dir", null)));

        // "/" is the OS root for the shell; the tool must see the same tree, not the workspace.
        List<String> hostRootNames;
        try (Stream<Path> stream = Files.list(Path.of("/"))) {
            hostRootNames = stream.map(p -> p.getFileName().toString()).limit(12).toList();
        }
        String slashList = text(tools.listFiles(RT, "/"));
        assertTrue(
                hostRootNames.stream().anyMatch(slashList::contains),
                "tool listing of '/' must agree with shell/JDK root: " + slashList);
        assertFalse(
                slashList.contains("../../"),
                "entries reached from '/' must be bare names, not relativized: " + slashList);
        assertTrue(shellOutput(primary, "ls -A /").contains("etc"));

        // "../" traversal is unrestricted in this backend; tool and shell must at least agree.
        String outsideName = "fs-probe-outside-" + UUID.randomUUID() + ".txt";
        Path outside = workspace.getParent().resolve(outsideName);
        Files.writeString(outside, "outside");
        try {
            assertEquals("outside", text(tools.readFile(RT, "../" + outsideName, null, null)));
            assertTrue(shellOutput(primary, "cat ../" + outsideName).contains("outside"));
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void metadataRoutesAreNotVisibleInShellProfile() throws Exception {
        Path store = Files.createDirectories(workspace.resolve("meta-store"));
        Files.createDirectories(store.resolve("memory"));
        Files.writeString(store.resolve("memory/note.md"), "internal memory");
        Files.writeString(store.resolve("AGENTS.md"), "internal rules");

        LocalFilesystemWithShell primary = new LocalFilesystemWithShell(workspace);
        HarnessAgent agent =
                build(
                        workspace,
                        primary,
                        Map.of(
                                "memory/", new LocalFilesystem(store, true, 10),
                                "AGENTS.md", new LocalFilesystem(store, true, 10)));
        AbstractFilesystem workspaceFs = agent.workspaceFilesystem();
        assertSame(primary, workspaceFs, "tools must use the primary filesystem in shell mode");
        assertInstanceOf(CompositeFilesystem.class, agent.getWorkspaceManager().getFilesystem());

        FilesystemTool tools = tool(agent);
        assertEquals(ERROR, tools.readFile(RT, "memory/note.md", null, null).getState());
        assertEquals(ERROR, tools.readFile(RT, "AGENTS.md", null, null).getState());
        assertFalse(shell(primary, "cat memory/note.md").isSuccess());
        assertFalse(shell(primary, "cat AGENTS.md").isSuccess());
        // The routed store itself still holds the content for framework services.
        assertTrue(Files.exists(store.resolve("memory/note.md")));
        assertTrue(Files.exists(store.resolve("AGENTS.md")));
    }

    @Test
    void shellWritesAreVisibleToEveryTool() throws Exception {
        LocalFilesystemWithShell primary = new LocalFilesystemWithShell(workspace);
        HarnessAgent agent = build(workspace, primary, Map.of());
        FilesystemTool tools = tool(agent);

        assertEquals(
                0,
                shell(primary, "mkdir -p shell-dir && printf 'from shell' > shell-dir/x.txt")
                        .exitCode());
        assertEquals("from shell", text(tools.readFile(RT, "shell-dir/x.txt", null, null)));
        assertTrue(
                text(tools.grepFiles(RT, "from shell", ".", "*.txt")).contains("shell-dir/x.txt"));
        assertTrue(text(tools.globFiles(RT, "**/x.txt", ".")).contains("shell-dir/x.txt"));
        assertTrue(text(tools.listFiles(RT, "shell-dir")).contains("x.txt"));
    }
}
