/*******************************************************************************
 * Copyright 2017-2026 TAXTELECOM, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *******************************************************************************/
package ru.taximaxim.codekeeper.ui.externalcalls;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.pgcodekeeper.core.utils.TempFile;

import ru.taximaxim.codekeeper.ui.UIConsts.CMD_VARS;
import ru.taximaxim.codekeeper.ui.consoles.UiProgressReporter;

public final class RunScriptExternal implements Runnable {

    private final String script;
    private final String cmd;
    private final UiProgressReporter reporter;
    private final Runnable postStep;
    private final ScriptOutput output;

    /**
     * Opens the stream the script is written to before the command runs.
     */
    @FunctionalInterface
    interface ScriptOutput {
        OutputStream open(Path file) throws IOException;
    }

    public RunScriptExternal(String script, UiProgressReporter reporter, String cmd, Runnable postStep) {
        this(script, reporter, cmd, postStep, Files::newOutputStream);
    }

    RunScriptExternal(String script, UiProgressReporter reporter, String cmd, Runnable postStep,
            ScriptOutput output) {
        this.script = script;
        this.cmd = cmd;
        this.reporter = reporter;
        this.postStep = postStep;
        this.output = output;
    }

    @Override
    public void run() {
        final StdStreamRedirector sr = new StdStreamRedirector(reporter);
        try (TempFile tempFile = new TempFile(Path.of(System.getProperty("java.io.tmpdir")), "tmp_migration_", ".sql")) { //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
            File outFile = tempFile.get().toFile();
            // A Writer, unlike PrintWriter, reports a failed write or close,
            // so the command never runs on a script cut short. The buffer
            // hands the script to the encoder in pieces: an unbuffered
            // OutputStreamWriter copies the whole text into one char array.
            try (Writer writer = new BufferedWriter(new OutputStreamWriter(
                    output.open(outFile.toPath()), StandardCharsets.UTF_8))) {
                writer.write(script);
            }
            // The path goes in after the command is split, so a space in the
            // temporary directory does not cut it into two arguments.
            String scriptPath = outFile.getAbsolutePath();
            List<String> command = Stream.of(cmd.split(" ")) //$NON-NLS-1$
                    .map(part -> part.replace(CMD_VARS.SCRIPT_PLACEHOLDER, scriptPath))
                    .toList();

            ProcessBuilder pb = new ProcessBuilder(command);
            sr.launchAndRedirect(pb);
        } catch (IOException ex) {
            throw new IllegalStateException(ex.getLocalizedMessage(), ex);
        } finally {
            reporter.terminate();
            postStep.run();
        }
    }
}