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
package io.agentscope.harness.agent.filesystem.sandbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
import io.agentscope.harness.agent.filesystem.model.FileData;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import io.agentscope.harness.agent.filesystem.util.UnifiedDiff;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Abstract base sandbox implementation with {@link #execute} as the core abstract method.
 *
 * <p>This class provides default implementations for all {@link AbstractFilesystem} methods by
 * delegating
 * to shell commands via {@link #execute}. File listing, grep, and glob use standard Unix
 * commands. Read uses server-side commands for paginated access. Non-empty writes delegate
 * content transfer to {@link #uploadFiles}. Edit runs a static inline Python script inside the
 * sandbox, with {@code old}/{@code new} passed base64-encoded on the command line (that alphabet
 * has no shell metacharacters, so user content cannot break out of its argument). The native
 * script returns status and a bounded diff. Edit falls back to download via {@link #downloadFiles},
 * Java replacement via {@link FilesystemUtils#stringReplacement(String, String, String, boolean)},
 * and re-upload via {@link #uploadFiles} when {@code python3} is unavailable.
 * Exclusive writes require {@link #execute} to run a POSIX-compatible shell whose {@code set -C}
 * prevents overwriting an existing file. Empty files use that exclusive placeholder directly;
 * non-empty writes require {@link #uploadFiles} to replace it. A backend without the exclusive
 * create guarantee must not back an atomic
 * {@link io.agentscope.harness.agent.bus.WorkspaceMessageBus}.
 *
 * <p>Subclasses must implement:
 * <ul>
 *   <li>{@link #execute} - execute a command in the sandbox</li>
 *   <li>{@link #uploadFiles} - upload files to the sandbox</li>
 *   <li>{@link #downloadFiles} - download files from the sandbox</li>
 *   <li>{@link #id()} - unique identifier for the sandbox instance</li>
 * </ul>
 */
public abstract class BaseSandboxFilesystem implements AbstractSandboxFilesystem {

    private static final Logger log = LoggerFactory.getLogger(BaseSandboxFilesystem.class);
    private static final int MAX_DIAGNOSTIC_CHARS = 1024;

    // A shared filesystem proxy can serve several sandboxes with identical paths.
    private record EditTarget(Object sandbox, String path) {}

    // Shared across proxies, with entries only for paths currently being edited.
    private static final Map<EditTarget, CountDownLatch> ACTIVE_EDITS = new ConcurrentHashMap<>();

    record EditScope(Object sandbox, RuntimeContext context) {}

    EditScope editScope(RuntimeContext context) {
        return new EditScope(this, context);
    }

    @Override
    public abstract String id();

    @Override
    public abstract ExecuteResponse execute(
            RuntimeContext runtimeContext, String command, Integer timeoutSeconds);

    @Override
    public abstract List<FileUploadResponse> uploadFiles(
            RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files);

    @Override
    public abstract List<FileDownloadResponse> downloadFiles(
            RuntimeContext runtimeContext, List<String> paths);

    @Override
    public LsResult ls(RuntimeContext runtimeContext, String path) {
        String escapedPath = FilesystemUtils.shellQuote(path);
        String cmd =
                "if [ ! -e "
                        + escapedPath
                        + " ]; then echo '__NOT_EXISTS__'; "
                        + "elif [ ! -d "
                        + escapedPath
                        + " ]; then echo '__NOT_A_DIR__'; "
                        + "else for f in "
                        + escapedPath
                        + "/* "
                        + escapedPath
                        + "/.[!.]* "
                        + escapedPath
                        + "/..?*; do "
                        + "  if [ -d \"$f\" ]; then "
                        + "    mtime=$(stat -c '%Y' \"$f\" 2>/dev/null || echo 0); "
                        + "    printf 'DIR:%s\\t%s\\n' \"$f\" \"$mtime\"; "
                        + "  elif [ -f \"$f\" ]; then "
                        + "    size=$(stat -c '%s' \"$f\" 2>/dev/null || echo 0); "
                        + "    mtime=$(stat -c '%Y' \"$f\" 2>/dev/null || echo 0); "
                        + "    printf 'FILE:%s\\t%s\\t%s\\n' \"$f\" \"$size\" \"$mtime\"; "
                        + "  fi; "
                        + "done; fi";

        ExecuteResponse result = execute(runtimeContext, cmd, null);
        if (!result.isSuccess() || result.truncated()) {
            return LsResult.fail(executeFailureMessage(result, "listing", path));
        }
        String output = result.output() != null ? result.output().strip() : "";

        if ("__NOT_EXISTS__".equals(output)) {
            return LsResult.fail("Path does not exist: " + path);
        }
        if ("__NOT_A_DIR__".equals(output)) {
            return LsResult.fail("Not a directory: " + path);
        }

        List<FileInfo> entries = new ArrayList<>();

        if (!output.isBlank()) {
            for (String line : output.split("\n")) {
                if (line.startsWith("DIR:")) {
                    String payload = line.substring(4);
                    String[] parts = payload.split("\t", 2);
                    String dirPath = parts[0];
                    long mtimeMs = parts.length > 1 ? parseEpochSeconds(parts[1]) : 0L;
                    entries.add(FileInfo.ofDir(dirPath, mtimeMs));
                } else if (line.startsWith("FILE:")) {
                    String payload = line.substring(5);
                    String[] parts = payload.split("\t", 3);
                    String filePath = parts[0];
                    long size = parts.length > 1 ? parseLongSafe(parts[1]) : 0L;
                    long mtimeMs = parts.length > 2 ? parseEpochSeconds(parts[2]) : 0L;
                    entries.add(FileInfo.ofFile(filePath, size, mtimeMs));
                }
            }
        }

        return LsResult.success(entries);
    }

    @Override
    public ReadResult read(RuntimeContext runtimeContext, String filePath, int offset, int limit) {
        String fileType = FilesystemUtils.getFileType(filePath);
        String escapedPath = FilesystemUtils.shellQuote(filePath);

        if (!"text".equals(fileType)) {
            String cmd = "base64 " + escapedPath + " 2>/dev/null";
            ExecuteResponse result = execute(runtimeContext, cmd, null);
            if (!result.isSuccess() || result.truncated()) {
                // Positive exit codes other than 124 (the timeout(1) convention — the command
                // did not complete) mean the command ran and base64 could not read the file;
                // stderr is discarded, so report the designed file_not_found signal instead of
                // an empty error.
                boolean commandRanAndFailedToRead =
                        !result.truncated()
                                && result.exitCode() != null
                                && result.exitCode() > 0
                                && result.exitCode() != 124;
                return commandRanAndFailedToRead
                        ? ReadResult.fail("File '" + filePath + "': file_not_found")
                        : ReadResult.fail(executeFailureMessage(result, "reading", filePath));
            }
            // POSIX base64 wraps output at 76 columns with \n separators; keep only the
            // base64 alphabet so the payload matches the single-line form the local and
            // remote backends emit and decodes with the strict Base64 decoder (#3966).
            String encoded = result.output() != null ? result.output().replaceAll("\\s+", "") : "";
            return ReadResult.success(new FileData(encoded, "base64"));
        }

        // BusyBox sed uses signed 32-bit line addresses even when Java computes a wider range.
        if (offset == Integer.MAX_VALUE) {
            return ReadResult.fail("Line offset exceeds the supported sandbox range");
        }
        int startLine = Math.max(0, offset) + 1;
        int endLine =
                limit > 0
                        ? (int) Math.min((long) Math.max(0, offset) + limit, Integer.MAX_VALUE)
                        : Integer.MAX_VALUE;
        // As with search, a non-JSON header protects content from provider response decoders.
        // Only the per-command completion frame carries state; file text is never a sentinel.
        String tag = "{agentscope-read-" + UUID.randomUUID() + "}";
        String quotedTag = FilesystemUtils.shellQuote(tag);
        String cmd =
                "{ printf '%s\\n' "
                        + quotedTag
                        + "; file="
                        + escapedPath
                        + "; if [ ! -f \"$file\" ]; then "
                        + "if [ -e \"$file\" ] || [ -L \"$file\" ]; then "
                        + "printf 'not a regular file'; __state=D; __rc=1; "
                        + "else __state=M; __rc=0; fi; "
                        + "elif [ ! -s \"$file\" ]; then __state=E; __rc=0; "
                        + "else __state=D; sed -n '"
                        + startLine
                        + ","
                        + endLine
                        + "p' \"$file\"; __rc=$?; fi; printf '\\n%s%s:%s\\n' "
                        + quotedTag
                        + " \"$__state\" \"$__rc\"; } 2>&1";

        ExecuteResponse result = execute(runtimeContext, cmd, null);
        if (!result.isSuccess() || result.truncated()) {
            return ReadResult.fail(executeFailureMessage(result, "reading", filePath));
        }
        // Let printf's status describe frame delivery, so truncation survives a failed sed.
        // The framed status remains authoritative when a text transport drops the exit code.
        String output = result.output() != null ? result.output() : "";
        String header = tag + "\n";
        String footer = "\n" + tag;
        int end = output.lastIndexOf(footer);
        String incomplete = "Sandbox could not complete reading '" + filePath + "'";
        if (!output.startsWith(header) || end < header.length()) {
            return ReadResult.fail(incomplete);
        }
        String completion = output.substring(end + footer.length()).stripTrailing();
        if (completion.length() < 3 || completion.charAt(1) != ':') {
            return ReadResult.fail(incomplete);
        }
        int status;
        try {
            status = Integer.parseInt(completion.substring(2));
        } catch (NumberFormatException ignored) {
            return ReadResult.fail(incomplete);
        }
        output = output.substring(header.length(), end);
        if (status != 0) {
            return ReadResult.fail(
                    executeFailureMessage(
                            new ExecuteResponse(output, status, false), "reading", filePath));
        }
        char state = completion.charAt(0);
        if (state == 'M' && output.isEmpty()) {
            return ReadResult.notFound(filePath);
        }
        if (state == 'E' && output.isEmpty()) {
            return ReadResult.success(
                    new FileData("System reminder: File exists but has empty contents", "utf-8"));
        }
        if (state != 'D') {
            return ReadResult.fail(incomplete);
        }
        if (output.endsWith("\n")) {
            output = output.substring(0, output.length() - 1);
        }
        return ReadResult.success(new FileData(output, "utf-8"));
    }

    @Override
    public WriteResult write(RuntimeContext runtimeContext, String filePath, String content) {
        String escapedPath = FilesystemUtils.shellQuote(filePath);
        // No "$(dirname ...)" here: the docker CLI on Windows hosts mangles arguments that
        // contain double-quoted command substitution before the container shell sees them
        // (upstream #3850), while an unquoted substitution would word-split parents that
        // contain spaces. Compute the parent in Java and pass it as a single-quoted literal.
        String parent = quotedParentDir(filePath);
        String mkdirPrefix = parent != null ? "mkdir -p " + parent + " 2>&1 || exit 1; " : "";
        String checkCmd =
                mkdirPrefix
                        + "if (set -C; : > "
                        + escapedPath
                        + ") 2>/dev/null; then exit 0; fi; if [ -e "
                        + escapedPath
                        + " ] || [ -L "
                        + escapedPath
                        + " ]; then echo 'EXISTS'; else echo 'CREATE_FAILED'; fi; exit 1";

        ExecuteResponse checkResult = execute(runtimeContext, checkCmd, null);
        Integer exitCode = checkResult.exitCode();
        if (exitCode == null || exitCode != 0) {
            if (exitCode != null
                    && checkResult.output() != null
                    && checkResult.output().strip().equals("EXISTS")) {
                return WriteResult.alreadyExists(filePath);
            }
            return WriteResult.fail(executeFailureMessage(checkResult, "writing", filePath));
        }

        if (content.isEmpty()) {
            return WriteResult.ok(filePath);
        }

        List<FileUploadResponse> responses =
                uploadFiles(
                        runtimeContext,
                        List.of(Map.entry(filePath, content.getBytes(StandardCharsets.UTF_8))));
        if (responses.isEmpty() || !responses.get(0).isSuccess()) {
            String err =
                    responses.isEmpty() ? "upload returned no response" : responses.get(0).error();
            WriteResult cleanup = delete(runtimeContext, filePath);
            String error = "Failed to write file '" + filePath + "': " + err;
            if (!cleanup.isSuccess()) {
                error += "; failed to remove placeholder: " + cleanup.error();
            }
            return WriteResult.fail(error);
        }

        return WriteResult.ok(filePath);
    }

    /**
     * Static Python helper executed via heredoc. User content never enters the command string
     * in raw form: {@code old}/{@code new} arrive base64-encoded (an alphabet with no shell
     * metacharacters), {@code sys.argv} carries the target path plus those encoded blobs, and
     * the script body is a constant. The status line precedes any diff so a truncated preview
     * cannot turn a successful mutation into a retry. Omit comment lines from the command to
     * leave room for the base64 arguments.
     */
    private static final String EDIT_SCRIPT =
            """
            import base64, os, sys, json, uuid
            target, old_b64, new_b64 = sys.argv[1], sys.argv[2], sys.argv[3]
            replace_all = sys.argv[4] == "true"
            def result(obj):
                print("__RESULT__" + json.dumps(obj))
            if not os.path.isfile(target):
                result({"error": "file_not_found"})
                sys.exit(0)
            try:
                old = base64.b64decode(old_b64).decode("utf-8")
                new = base64.b64decode(new_b64).decode("utf-8")
            except Exception as e:
                result({"error": "read_failed", "detail": str(e)})
                sys.exit(0)
            if old == "":
                result({"error": "string_not_found"})
                sys.exit(0)
            try:
                # Replace the symlink target, preserving the link itself.
                real = os.path.realpath(target)
                # Hold the descriptor through os.replace, until this process exits.
                # A waiter may have opened the old inode before the preceding rename.
                while True:
                    locked = open(real, "r+b" if os.access(real, os.W_OK) else "rb")
                    try:
                        import fcntl
                        fcntl.flock(locked, fcntl.LOCK_EX)
                    except (ImportError, OSError) as e:
                        result({"error": "lock_failed", "detail": str(e)})
                        sys.exit(0)
                    if os.path.samefile(locked.fileno(), real):
                        break
                    locked.close()
                text = locked.read().decode("utf-8")
            except Exception as e:
                result({"error": "read_failed", "detail": str(e)})
                sys.exit(0)
            # Same LF normalization as FilesystemUtils.stringReplacement, so the native path
            # and the transfer fallback accept and reject exactly the same edits. The escapes
            # are doubled: a text block would otherwise turn them into real CR/LF bytes and
            # split the Python string literal across lines.
            def norm(s):
                return s.replace("\\r\\n", "\\n").replace("\\r", "\\n")
            text, old, new = norm(text), norm(old), norm(new)
            if len(text) == 0:
                result({"error": "empty"})
                sys.exit(0)
            count = text.count(old)
            if count == 0:
                result({"error": "string_not_found"})
                sys.exit(0)
            if count > 1 and not replace_all:
                result({"error": "multiple_occurrences", "count": count})
                sys.exit(0)
            out = text.replace(old, new) if replace_all else text.replace(old, new, 1)
            out_bytes = out.encode("utf-8")
            # uuid4 keeps the temp name unique per edit even when concurrent edits
            # share a long-lived shell process (os.getpid() would not be unique).
            # A hard process kill before os.replace can leave this uniquely named sibling
            # behind; it is visible in directory listings and can enter a workspace snapshot.
            # Do not sweep by age here: a slow concurrent edit could still own such a file.
            tmp_out = real + ".agentscope-edit-tmp-" + uuid.uuid4().hex
            try:
                # Failure here (including a read-only directory that forbids creating
                # the temp file, or os.replace failing) leaves the target untouched:
                # nothing is written to `real` until the atomic rename succeeds, and a
                # non-atomic copy fallback would reintroduce the truncate-on-failure
                # risk. Java then retries via the transfer path, whose shell
                # redirection needs only file write permission.
                # stat and the write share this try so a target that disappears between
                # the read above and this point maps to a write_failed result instead of
                # an uncaught traceback.
                st = os.stat(real)
                with open(tmp_out, "wb") as f:
                    f.write(out_bytes)
                os.chmod(tmp_out, st.st_mode)
                os.replace(tmp_out, real)
            except Exception as e:
                try:
                    if os.path.exists(tmp_out):
                        os.remove(tmp_out)
                except Exception:
                    pass
                result({"error": "write_failed", "detail": str(e)})
                sys.exit(0)
            result({"count": count})
            sys.stdout.flush()
            """
                    .replaceAll("(?m)^ *#.*\\n", "");

    private static final String EDIT_DIFF_SCRIPT =
            """
            # Keep the status independent of the preview so a transport cutoff cannot retry a write.
            import io
            budget = %d + 1
            def append_lines(body, prefix, source, start, end):
                while start < end and body.tell() < budget:
                    body.write(prefix)
                    limit = min(end, start + budget - body.tell())
                    stop = source.find("\\n", start, limit) + 1 or limit
                    body.write(source[start:stop])
                    if stop == end and source[end - 1] != "\\n":
                        body.write("\\n\\\\ No newline at end of file\\n")
                    start = stop

            def line_range(source, start, end, preceding):
                count = source.count("\\n", start, end)
                if end > start and source[end - 1] != "\\n":
                    count += 1
                if count == 0:
                    return f"{preceding},0"
                return str(preceding + 1) if count == 1 else f"{preceding + 1},{count}"

            def preview():
                preview_buffer = io.StringIO()
                char_delta = len(new) - len(old)
                line_delta = new.count("\\n") - old.count("\\n")
                previous_start = preceding = replacements = 0
                match = text.find(old)
                while match >= 0 and preview_buffer.tell() < budget:
                    left = text.rfind("\\n", 0, match) + 1
                    for _ in range(3):
                        if left:
                            left = text.rfind("\\n", 0, left - 1) + 1
                    preceding += text.count("\\n", previous_start, left)
                    previous_start = left
                    new_left = left + replacements * char_delta
                    new_preceding = preceding + replacements * line_delta
                    body = io.StringIO()
                    end = left
                    # Group matches on the same line, then merge overlapping context.
                    while True:
                        start = text.rfind("\\n", end, match) + 1 or end
                        append_lines(body, " ", text, end, start)
                        new_start = start + replacements * char_delta
                        end = start
                        while True:
                            tail = match + len(old)
                            replacements += 1
                            if tail >= end:
                                new_tail = tail + replacements * char_delta
                                if text[tail-1] == "\\n" and (not new_tail or out[new_tail-1] == "\\n"):
                                    end = tail
                                else:
                                    end = text.find("\\n", tail) + 1 or len(text)
                            match = text.find(old, tail)
                            if match < 0 or match >= end:
                                break
                        append_lines(body, "-", text, start, end)
                        append_lines(body, "+", out, new_start, end + replacements * char_delta)
                        if match < 0 or text.count("\\n", end, match) > 6:
                            break
                    right = end
                    for _ in range(3):
                        right = text.find("\\n", right) + 1 or len(text)
                    append_lines(body, " ", text, end, right)
                    old_range = line_range(text, left, right, preceding)
                    new_range = line_range(out, new_left, right + replacements * char_delta, new_preceding)
                    preview_buffer.write(f"@@ -{old_range} +{new_range} @@\\n")
                    preview_buffer.write(body.getvalue())
                return preview_buffer.getvalue()[:budget]

            if text != out:
                print("__DIFF__" + json.dumps(preview()))
            """
                    .formatted(UnifiedDiff.MAX_CHARS)
                    .replaceAll("(?m)^ *#.*\\n", "");

    private static final String TRUNCATED_DIFF_SCRIPT =
            "if text != out: print('__DIFF__' + json.dumps('\\n[diff truncated]'))\n";

    private static final String EDIT_HEREDOC_DELIMITER = "__AGENTSCOPE_EDIT_PY__";

    private static final String EDIT_RESULT_MARKER = "__RESULT__";
    private static final String EDIT_DIFF_MARKER = "__DIFF__";

    /**
     * Upper bound on the whole command string, in bytes.
     *
     * <p>The command is handed to the backend as a single argv element ({@code sh -c '<cmd>'}), so
     * the kernel's {@code MAX_ARG_STRLEN} (32 pages = 128 KiB on Linux) applies to it in total,
     * not per argument. The script body, the target path and the quoting all draw from the same
     * budget as the two base64 payloads, hence the whole-string check. 112 KiB leaves 16 KiB of
     * headroom below the kernel limit; measured E2BIG starts at 128 KiB.
     */
    private static final int MAX_INLINE_COMMAND_BYTES = 112 * 1024;

    private static final ObjectMapper NATIVE_RESULT_MAPPER = new ObjectMapper();

    /**
     * Whether a {@code __RESULT__} payload reports {@code write_failed}, i.e. the atomic write
     * did not touch the target and the transfer path should retry.
     */
    private static boolean isWriteFailed(String payload) {
        try {
            NativeScriptResult parsed =
                    NATIVE_RESULT_MAPPER.readValue(payload.trim(), NativeScriptResult.class);
            return parsed != null && "write_failed".equals(parsed.error());
        } catch (Exception e) {
            // Unparseable payloads are reported by mapNativeResult instead.
            return false;
        }
    }

    /**
     * Edits the file by replacing {@code oldString} with {@code newString} in the sandbox.
     *
     * <p>Runs a static inline Python script in the sandbox, with {@code old}/{@code new} passed
     * base64-encoded on the command line (the base64 alphabet has no shell metacharacters, so
     * user content cannot break out of its argument). Only status and a bounded diff are
     * returned. Falls back to download → Java replacement → re-upload when {@code python3} is
     * missing or the native write fails.
     *
     * <p>Arguments so large that the command would exceed {@link #MAX_INLINE_COMMAND_BYTES} are
     * rejected with a diagnostic instead of being transferred: {@code old}/{@code new} are edit
     * fragments, so an oversized request is a sign it should be split into several edits.
     *
     * <p>Edits through proxies sharing a sandbox object serialize by path within the JVM,
     * including transfer fallback. Native edits also use an advisory file lock across
     * processes. If locking fails, the edit fails without an unlocked upload.
     *
     * <p>Contract: the edit is performed through the resolved target ({@code realpath}), so
     * editing a symlink writes through to the file it points at and the symlink itself is
     * preserved. The native path writes only via a same-directory temp file + atomic rename,
     * so a {@code write_failed} result means the file is unchanged; {@code edit()} then
     * retries through the transfer path, whose shell redirection needs only file write
     * permission. A hard kill between temp creation and rename can leave a uniquely named
     * sibling temp file in the workspace. It may appear in listings or snapshots; the
     * implementation does not sweep these because an age-based cleanup could race with a slow
     * concurrent edit.
     *
     * @param runtimeContext per-call agent context; may be {@code null}
     * @param filePath path of the file to edit
     * @param oldString literal string to find; must be non-empty
     * @param newString replacement string; must not be {@code null} — pass an empty string to
     *        delete the matched text (this keeps the normal replacement semantics)
     * @param replaceAll replace every occurrence instead of only the first
     * @return {@link EditResult#ok} with the occurrence count, or {@link EditResult#fail}
     */
    @Override
    public EditResult edit(
            RuntimeContext runtimeContext,
            String filePath,
            String oldString,
            String newString,
            boolean replaceAll) {
        EditResult invalid = FilesystemUtils.validateEditArguments(oldString, newString);
        if (invalid != null) {
            return invalid;
        }

        String cmd =
                nativeEditCommand(filePath, oldString, newString, replaceAll, EDIT_DIFF_SCRIPT);
        if (commandSizeBytes(cmd) > MAX_INLINE_COMMAND_BYTES) {
            // Keep the preview script from displacing edits that fit the original command budget.
            cmd =
                    nativeEditCommand(
                            filePath, oldString, newString, replaceAll, TRUNCATED_DIFF_SCRIPT);
            int commandBytes = commandSizeBytes(cmd);
            if (commandBytes > MAX_INLINE_COMMAND_BYTES) {
                return EditResult.fail(
                        "Error: edit arguments are too large ("
                                + (commandBytes / 1024)
                                + " KiB encoded, limit "
                                + (MAX_INLINE_COMMAND_BYTES / 1024)
                                + " KiB). Split the edit into smaller pieces.");
            }
        }

        // A transfer fallback spans multiple calls, so keep the slot until upload completes.
        EditScope scope = editScope(runtimeContext);
        EditTarget target = new EditTarget(scope.sandbox(), filePath);
        CountDownLatch done = new CountDownLatch(1);
        CountDownLatch pending;
        while ((pending = ACTIVE_EDITS.putIfAbsent(target, done)) != null) {
            try {
                pending.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return EditResult.fail("Interrupted waiting to edit '" + filePath + "'");
            }
        }
        try {
            return executeEdit(scope.context(), filePath, oldString, newString, replaceAll, cmd);
        } finally {
            ACTIVE_EDITS.remove(target);
            done.countDown();
        }
    }

    private EditResult executeEdit(
            RuntimeContext runtimeContext,
            String filePath,
            String oldString,
            String newString,
            boolean replaceAll,
            String cmd) {
        ExecuteResponse execResult;
        try {
            execResult = execute(runtimeContext, cmd, null);
        } catch (Exception e) {
            log.warn("[sandbox-fs] native edit execute failed, falling back to transfer", e);
            return editViaTransfer(runtimeContext, filePath, oldString, newString, replaceAll);
        }
        String output = execResult.output() != null ? execResult.output() : "";
        int marker = output.indexOf(EDIT_RESULT_MARKER);
        if (marker >= 0) {
            int start = marker + EDIT_RESULT_MARKER.length();
            int newline = output.indexOf('\n', start);
            String payload = output.substring(start, newline < 0 ? output.length() : newline);
            if (isWriteFailed(payload)) {
                // The native path writes target only via a same-directory temp + rename,
                // so a failure here means target is untouched. Retry through the transfer
                // path, whose shell redirection needs only file write permission and can
                // succeed where a read-only directory blocked the temp file.
                log.warn(
                        "[sandbox-fs] native edit write failed ({}), falling back to transfer",
                        payload.trim());
                return editViaTransfer(runtimeContext, filePath, oldString, newString, replaceAll);
            }
            return mapNativeResult(
                    filePath,
                    oldString,
                    payload,
                    nativeDiff(output, newline, execResult.truncated()));
        }
        if (isPythonMissing(execResult)) {
            return editViaTransfer(runtimeContext, filePath, oldString, newString, replaceAll);
        }
        // No __RESULT__ line and python3 did run: an execution-layer failure (timeout, transport,
        // interpreter crash). Same convention as ls/read/grep/glob.
        return EditResult.fail(executeFailureMessage(execResult, "editing", filePath));
    }

    private static String nativeEditCommand(
            String filePath,
            String oldString,
            String newString,
            boolean replaceAll,
            String previewScript) {
        return "python3 - "
                + FilesystemUtils.shellQuote(filePath)
                + " "
                + FilesystemUtils.shellQuote(encodeBase64(oldString))
                + " "
                + FilesystemUtils.shellQuote(encodeBase64(newString))
                + " "
                + (replaceAll ? "true" : "false")
                + " <<'"
                + EDIT_HEREDOC_DELIMITER
                + "'\n"
                + EDIT_SCRIPT
                + previewScript
                + EDIT_HEREDOC_DELIMITER
                + "\n__ec=$?; exit $__ec";
    }

    private static String encodeBase64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static int commandSizeBytes(String cmd) {
        return cmd.getBytes(StandardCharsets.UTF_8).length;
    }

    private static boolean isPythonMissing(ExecuteResponse response) {
        // 127 = command not found, 126 = found but not executable (e.g. python3 present but
        // with the execute bit cleared). Both mean the native path cannot run.
        if (response.exitCode() != null
                && (response.exitCode() == 127 || response.exitCode() == 126)) {
            return true;
        }
        String out = response.output() != null ? response.output().toLowerCase() : "";
        return out.contains("python3")
                && (out.contains("not found")
                        || out.contains("no such")
                        || out.contains("permission denied")
                        || out.contains("not executable"));
    }

    /** Only the JSON line following the status belongs to the preview. Stderr may follow it. */
    private static String nativeDiff(String output, int newline, boolean truncated) {
        if (newline < 0 || !output.startsWith(EDIT_DIFF_MARKER, newline + 1)) {
            return truncated ? UnifiedDiff.TRUNCATED : "";
        }
        int start = newline + 1 + EDIT_DIFF_MARKER.length();
        int end = output.indexOf('\n', start);
        String json = output.substring(start, end < 0 ? output.length() : end);
        try {
            return UnifiedDiff.bound(NATIVE_RESULT_MAPPER.readValue(json, String.class));
        } catch (Exception ignored) {
            // The edit already succeeded. Never retry it because a preview was cut off.
            return UnifiedDiff.TRUNCATED;
        }
    }

    private static EditResult mapNativeResult(
            String filePath, String oldString, String json, String hunks) {
        // Parse with a real JSON parser rather than substring matching: the "detail" value
        // embeds exception text that may itself contain user-controlled paths, so scanning the
        // raw payload can misclassify (e.g. a path containing "string_not_found").
        NativeScriptResult parsed;
        try {
            parsed = NATIVE_RESULT_MAPPER.readValue(json.trim(), NativeScriptResult.class);
        } catch (Exception e) {
            log.warn("[sandbox-fs] unparseable native edit result: {}", json.trim(), e);
            return EditResult.fail("Error editing file '" + filePath + "': " + json.trim());
        }
        if (parsed == null) {
            return EditResult.fail("Error editing file '" + filePath + "': " + json.trim());
        }
        String error = parsed.error();
        if ("multiple_occurrences".equals(error)) {
            int count = parsed.count() != null ? parsed.count() : 1;
            if (count > 1) {
                return EditResult.fail(
                        "Error: String '"
                                + oldString
                                + "' appears "
                                + count
                                + " times in file. "
                                + "Use replaceAll=true to replace all instances, or provide a more"
                                + " specific string with surrounding context.");
            }
            return EditResult.fail(
                    "Error: String '"
                            + oldString
                            + "' appears multiple times. Use replaceAll=true to replace all"
                            + " occurrences.");
        }
        if ("lock_failed".equals(error)) {
            return EditResult.fail("Error locking file '" + filePath + "': " + parsed.detail());
        }
        if ("string_not_found".equals(error)) {
            return EditResult.fail("Error: String not found in file: '" + oldString + "'");
        }
        if ("file_not_found".equals(error)) {
            return EditResult.fail("Error: File '" + filePath + "' not found");
        }
        if ("empty".equals(error)) {
            return EditResult.fail("Error: File '" + filePath + "' is empty");
        }
        if (error != null) {
            // read_failed / write_failed and any future token, with the script's detail.
            return EditResult.fail("Error editing file '" + filePath + "': " + json.trim());
        }
        if (parsed.count() != null) {
            return EditResult.ok(filePath, parsed.count(), hunks);
        }
        return EditResult.fail("Error editing file '" + filePath + "': " + json.trim());
    }

    /** The {@code __RESULT__} payload the sandbox script prints on a single line. */
    private record NativeScriptResult(String error, Integer count, String detail) {}

    /**
     * Fallback when {@code python3} is unavailable: download, replace in Java, re-upload.
     *
     * <p>Unlike the native path, symlink handling here is delegated to {@link #uploadFiles}:
     * this method re-uploads against {@code filePath} as given (it does not resolve
     * {@code realpath}), so a backend whose upload writes through the link preserves it, while
     * a backend that replaces the path may replace the symlink itself. The native path
     * guarantees preservation; this fallback does not.
     */
    private EditResult editViaTransfer(
            RuntimeContext runtimeContext,
            String filePath,
            String oldString,
            String newString,
            boolean replaceAll) {
        List<FileDownloadResponse> downloaded = downloadFiles(runtimeContext, List.of(filePath));
        if (downloaded.isEmpty() || !downloaded.get(0).isSuccess()) {
            // Distinguish "the backend could not read the file" (permissions, transport, a
            // truncated response) from "the path does not exist": reporting a download failure
            // as file_not_found sends the caller off to re-read a file it already has.
            String cause = downloaded.isEmpty() ? "no response" : downloaded.get(0).error();
            return EditResult.fail(
                    "Error: Could not read file '"
                            + filePath
                            + "' for editing: "
                            + (cause != null ? cause : "unknown error"));
        }
        byte[] contentBytes = downloaded.get(0).content();
        if (contentBytes == null || contentBytes.length == 0) {
            return EditResult.fail("Error: File '" + filePath + "' is empty");
        }
        // Fail on malformed UTF-8 instead of silently replacing bytes: the native Python
        // path decodes strictly, so the fallback must not quietly re-encode a legacy-encoding
        // file it cannot represent.
        String content;
        try {
            content = FilesystemUtils.decodeUtf8Strict(contentBytes);
        } catch (CharacterCodingException e) {
            return EditResult.fail(
                    "Error editing file '" + filePath + "': file is not valid UTF-8");
        }

        FilesystemUtils.ReplacementResult result =
                FilesystemUtils.stringReplacement(content, oldString, newString, replaceAll);

        if (!result.isSuccess()) {
            return EditResult.fail(result.error());
        }

        String newContent = result.content();
        int occurrences = result.occurrences();

        List<FileUploadResponse> uploaded =
                uploadFiles(
                        runtimeContext,
                        List.of(Map.entry(filePath, newContent.getBytes(StandardCharsets.UTF_8))));
        if (uploaded.isEmpty() || !uploaded.get(0).isSuccess()) {
            String err =
                    uploaded.isEmpty() ? "upload returned no response" : uploaded.get(0).error();
            return EditResult.fail("Error writing edited file '" + filePath + "': " + err);
        }

        return EditResult.ok(
                filePath,
                occurrences,
                UnifiedDiff.hunks(content, newContent, oldString, newString));
    }

    @Override
    public GrepResult grep(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        String searchPath = FilesystemUtils.shellQuote(path != null ? path : ".");
        String patternEscaped = FilesystemUtils.shellQuote(pattern);
        String cmd;
        if (glob != null && !glob.isBlank()) {
            // BusyBox grep has no --include. Let find filter names and batch exact file arguments.
            // Keep search text out of find's -exec template, where {} and ; have meaning.
            // -H follows a symlink search root without following links discovered below it.
            // BusyBox find can ignore a non-final batch's failure. Stream matches on fd 3,
            // leaving the substitution to collect only the batches' failure flags.
            String grepBatch =
                    "grep -HnF -e \"$__agentscope_grep_pattern\" -- \"$@\" >&3; "
                            + "__ec=$?; if [ \"$__ec\" -gt 1 ]; then printf F; exit \"$__ec\"; fi";
            cmd =
                    "__agentscope_grep_pattern="
                            + patternEscaped
                            + "; export __agentscope_grep_pattern; { __failed=$(find -H "
                            + searchPath
                            + " -type f -name "
                            + FilesystemUtils.shellQuote(stripRecursivePrefix(glob))
                            + " -exec sh -c "
                            + FilesystemUtils.shellQuote(grepBatch)
                            + " _ {} +); __ec=$?; "
                            + "if [ \"$__ec\" -eq 0 ] && [ -n \"$__failed\" ]; then __ec=2; fi; "
                            + "exit \"$__ec\"; } 3>&1";
        } else {
            cmd =
                    "grep -rHnF -e "
                            + patternEscaped
                            + " -- "
                            + searchPath
                            + "; __ec=$?; if [ \"$__ec\" -gt 1 ]; then exit \"$__ec\"; fi";
        }

        ExecuteResponse result = executeSearch(runtimeContext, cmd);
        if (!result.isSuccess() || result.truncated()) {
            return GrepResult.fail(
                    executeFailureMessage(result, "searching", path != null ? path : "."));
        }
        String output = result.output();

        if (output.isEmpty()) {
            return GrepResult.success(List.of());
        }

        List<GrepMatch> matches = new ArrayList<>();
        for (String line : output.split("\n")) {
            String[] parts = line.split(":", 3);
            if (parts.length >= 3) {
                try {
                    matches.add(new GrepMatch(parts[0], Integer.parseInt(parts[1]), parts[2]));
                } catch (NumberFormatException e) {
                    // skip malformed lines
                }
            }
        }

        return GrepResult.success(matches);
    }

    @Override
    public GlobResult glob(RuntimeContext runtimeContext, String pattern, String path) {
        String escapedPath = FilesystemUtils.shellQuote(path != null ? path : "/");
        String escapedPattern = FilesystemUtils.shellQuote(stripRecursivePrefix(pattern));

        // Stream records from find in batches; its exit status remains the search status.
        String statBatch =
                "for f do meta=$(stat -c '%s\t%Y' \"$f\" 2>/dev/null) || meta='0\t-'; "
                        + "printf 'FILE:%s\\t%s\\n' \"$f\" \"$meta\"; done";
        String cmd =
                "find "
                        + escapedPath
                        + " -type f -name "
                        + escapedPattern
                        + " -exec sh -c "
                        + FilesystemUtils.shellQuote(statBatch)
                        + " _ {} +";

        ExecuteResponse result = executeSearch(runtimeContext, cmd);
        if (!result.isSuccess()) {
            return GlobResult.fail(
                    executeFailureMessage(result, "globbing", path != null ? path : "/"));
        }
        if (result.truncated()) {
            return GlobResult.TRUNCATED;
        }
        String output = result.output();

        if (output.isEmpty()) {
            return GlobResult.success(List.of());
        }

        List<FileInfo> entries = new ArrayList<>();
        for (String line : output.split("\n")) {
            if (!line.startsWith("FILE:")) {
                continue;
            }
            String[] parts = line.substring(5).split("\t", 3);
            if (parts.length >= 3) {
                long size = parseLongSafe(parts[1]);
                try {
                    entries.add(
                            FileInfo.ofFile(
                                    parts[0],
                                    size,
                                    Math.multiplyExact(Long.parseLong(parts[2].trim()), 1000L)));
                } catch (NumberFormatException | ArithmeticException ignored) {
                    entries.add(FileInfo.ofFile(parts[0], size, ""));
                }
            }
        }

        entries.sort(Comparator.comparing(FileInfo::path));
        return GlobResult.success(entries);
    }

    private ExecuteResponse executeSearch(RuntimeContext runtimeContext, String command) {
        // Make the status explicit for transports that return only text. Merge diagnostics
        // before the footer, and let printf's exit status describe delivery of the frame so
        // backends still report truncation even when the search itself failed.
        // The non-JSON header also prevents text transports from mistaking a JSON match for
        // an execution response.
        String tag = "{agentscope-search-" + UUID.randomUUID() + "}";
        String quotedTag = FilesystemUtils.shellQuote(tag);
        String framedCommand =
                "{ printf '%s\\n' "
                        + quotedTag
                        + "; (\n"
                        + command
                        + "\n); __rc=$?; printf '\\n%s%s\\n' "
                        + quotedTag
                        + " \"$__rc\"; } 2>&1";
        ExecuteResponse result = execute(runtimeContext, framedCommand, null);
        if (!result.isSuccess() || result.truncated()) {
            return result;
        }
        String output = result.output() != null ? result.output() : "";
        String header = tag + "\n";
        String footer = "\n" + tag;
        int end = output.lastIndexOf(footer);
        if (output.startsWith(header) && end >= header.length()) {
            try {
                int status =
                        Integer.parseInt(output.substring(end + footer.length()).stripTrailing());
                return new ExecuteResponse(output.substring(header.length(), end), status, false);
            } catch (NumberFormatException ignored) {
                // A cut-off or malformed footer is not a completed search.
            }
        }
        return new ExecuteResponse(
                "sandbox command did not return a completion status", null, false);
    }

    @Override
    public WriteResult delete(RuntimeContext runtimeContext, String path) {
        AbstractFilesystem.validatePath(path);
        String escapedPath = FilesystemUtils.shellQuote(path);
        String cmd = "rm -rf " + escapedPath;
        ExecuteResponse result = execute(runtimeContext, cmd, null);
        if (result.exitCode() != 0) {
            return WriteResult.fail("Error deleting '" + path + "': " + result.output());
        }
        return WriteResult.ok(path);
    }

    @Override
    public WriteResult move(RuntimeContext runtimeContext, String fromPath, String toPath) {
        AbstractFilesystem.validatePath(fromPath);
        AbstractFilesystem.validatePath(toPath);
        String escapedFrom = FilesystemUtils.shellQuote(fromPath);
        String escapedTo = FilesystemUtils.shellQuote(toPath);
        String parent = quotedParentDir(toPath);
        String mkdirPrefix = parent != null ? "mkdir -p " + parent + " 2>&1 && " : "";
        String cmd = mkdirPrefix + "mv " + escapedFrom + " " + escapedTo;
        ExecuteResponse result = execute(runtimeContext, cmd, null);
        if (result.exitCode() != 0) {
            return WriteResult.fail(
                    "Error moving '" + fromPath + "' to '" + toPath + "': " + result.output());
        }
        return WriteResult.ok(toPath);
    }

    @Override
    public boolean exists(RuntimeContext runtimeContext, String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String escapedPath = FilesystemUtils.shellQuote(path);
        ExecuteResponse result =
                execute(runtimeContext, "test -e " + escapedPath + " && echo yes || echo no", null);
        return result.output() != null && result.output().strip().startsWith("yes");
    }

    /**
     * Builds the failure message for a non-successful {@link #execute} response, prefixing the
     * operation context and falling back to the exit code when the response carries no
     * diagnostic output.
     */
    private static String executeFailureMessage(
            ExecuteResponse result, String operation, String target) {
        String prefix = "Error " + operation + " '" + target + "': ";
        if (result.truncated()) {
            prefix += "sandbox output was truncated";
            if (result.isSuccess()) {
                return prefix;
            }
            prefix += "; ";
        }
        String detail = result.output();
        if (detail == null || detail.isBlank()) {
            return prefix + "exit code " + result.exitCode();
        }
        if (detail.length() > MAX_DIAGNOSTIC_CHARS) {
            // File commands can emit partial data before or after a diagnostic on stderr.
            int half = MAX_DIAGNOSTIC_CHARS / 2;
            return prefix
                    + "exit code "
                    + result.exitCode()
                    + ": "
                    + detail.substring(0, half)
                    + "\n...\n"
                    + detail.substring(detail.length() - half);
        }
        return prefix + detail;
    }

    /**
     * Returns the shell-quoted parent directory of {@code filePath}, or {@code null} when the
     * path sits at the filesystem root or in the current directory and no parent creation is
     * needed.
     */
    private static String quotedParentDir(String filePath) {
        int slash = filePath.lastIndexOf('/');
        if (slash <= 0) {
            return null;
        }
        return FilesystemUtils.shellQuote(filePath.substring(0, slash));
    }

    /**
     * Strips the recursive glob prefix {@code **&#47;} from a pattern so it can be passed to
     * tools like {@code find -name} or {@code grep --include=} that match only the filename
     * portion. For example, {@code **&#47;*.java} becomes {@code *.java}.
     *
     * @param pattern the glob pattern, may be {@code null}
     * @return the pattern with any leading {@code **&#47;} removed, or the original value if absent
     */
    private static String stripRecursivePrefix(String pattern) {
        if (pattern != null && pattern.startsWith("**/")) {
            return pattern.substring(3);
        }
        return pattern;
    }

    private static long parseLongSafe(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static long parseEpochSeconds(String s) {
        long epochSec = parseLongSafe(s);
        return epochSec * 1000;
    }
}
