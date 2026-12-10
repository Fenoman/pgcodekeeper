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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import ru.taximaxim.codekeeper.ui.UIConsts.CMD_VARS;
import ru.taximaxim.codekeeper.ui.consoles.UiProgressReporter;

/**
 * An external migration hands the client the whole script, keeps nothing the
 * client prints and stops the client when the run is cancelled.
 *
 * <p>The tests start real programs ({@code cp}, {@code cat}, {@code tail},
 * {@code true}), so they run where those exist.</p>
 */
@Timeout(60)
class RunScriptExternalTest {

    private static final String SCRIPT = "CREATE TABLE public.t (id integer);\n"; //$NON-NLS-1$
    private static final String TMPDIR = "java.io.tmpdir"; //$NON-NLS-1$
    private static final String CURRENT_THREAD = "getCurrentThreadAllocatedBytes"; //$NON-NLS-1$
    private static final String ALL_THREADS = "getTotalThreadAllocatedBytes"; //$NON-NLS-1$

    @TempDir
    private Path dir;

    /**
     * A migration script that could not be written is not handed to the
     * command.
     *
     * <p>Why. The command reads the script from a temporary file. A file left
     * empty or cut at a statement boundary runs as a smaller migration that
     * succeeds, and a command without a single transaction commits the part
     * it got.</p>
     */
    @Test
    void aScriptThatCannotBeWrittenIsNotRun() throws IOException {
        Path copied = dir.resolve("copied.sql"); //$NON-NLS-1$
        String cmd = "cp " + CMD_VARS.SCRIPT_PLACEHOLDER + ' ' + copied; //$NON-NLS-1$

        run(cmd, Files::newOutputStream);
        assertEquals(SCRIPT, Files.readString(copied, StandardCharsets.UTF_8),
                "with a healthy file the command must run on the whole script"); //$NON-NLS-1$
        Files.delete(copied);

        assertThrows(IllegalStateException.class, () -> run(cmd, file -> new FailingStream()),
                "a script that could not be written must fail the run"); //$NON-NLS-1$
        assertFalse(Files.exists(copied),
                "and the command must not run on what was left of it"); //$NON-NLS-1$
    }

    /**
     * Writing the script costs a fixed buffer, not a second copy of the text,
     * and the whole script still reaches the file.
     *
     * <p>Why. A migration of a whole database is tens of megabytes of SQL,
     * and a UTF-16 copy of it doubles that on the heap while it is written.
     */
    @Test
    void writingTheScriptDoesNotCopyItWhole() throws ReflectiveOperationException {
        String script = "-".repeat(16 << 20); //$NON-NLS-1$
        UiProgressReporter reporter = mock(UiProgressReporter.class);
        String cmd = "true " + CMD_VARS.SCRIPT_PLACEHOLDER; //$NON-NLS-1$
        var written = new CountingStream();
        RunScriptExternal.ScriptOutput output = file -> written;

        long before = allocatedBytes(CURRENT_THREAD);
        assertTrue(before >= 0, "the JVM must count the bytes a thread allocates"); //$NON-NLS-1$
        new RunScriptExternal(script, reporter, cmd, () -> {}, output).run();
        long allocated = allocatedBytes(CURRENT_THREAD) - before;

        assertEquals(script.length(), written.count, "the whole script must reach the file"); //$NON-NLS-1$
        assertTrue(allocated < script.length(), "writing a script of " //$NON-NLS-1$
                + script.length() + " characters allocated " + allocated + " bytes"); //$NON-NLS-1$ //$NON-NLS-2$
    }

    /**
     * What the client prints is not kept: a migration echoed by {@code psql -e}
     * is as large as the script itself.
     */
    @Test
    void theOutputOfTheCommandIsNotKept() throws ReflectiveOperationException {
        String script = "-".repeat(16 << 20); //$NON-NLS-1$
        String cmd = "cat " + CMD_VARS.SCRIPT_PLACEHOLDER; //$NON-NLS-1$

        long before = allocatedBytes(ALL_THREADS);
        assertTrue(before >= 0, "the JVM must count the bytes threads allocate"); //$NON-NLS-1$
        new RunScriptExternal(script, mock(UiProgressReporter.class), cmd, () -> {},
                Files::newOutputStream).run();
        long allocated = allocatedBytes(ALL_THREADS) - before;

        assertTrue(allocated < script.length(), "running a command that printed " //$NON-NLS-1$
                + script.length() + " bytes allocated " + allocated + " bytes"); //$NON-NLS-1$ //$NON-NLS-2$
    }

    /**
     * Cancelling the run stops the client. A client left running finishes the
     * migration the user cancelled.
     */
    @Test
    void cancellingTheRunStopsTheCommand() throws Exception {
        String cmd = "tail -f " + CMD_VARS.SCRIPT_PLACEHOLDER; //$NON-NLS-1$
        Thread runner = new Thread(() -> run(cmd, Files::newOutputStream),
                "external run under test"); //$NON-NLS-1$
        runner.start();
        ProcessHandle command = startedChild("tail"); //$NON-NLS-1$
        try {
            runner.interrupt();
            runner.join(TimeUnit.SECONDS.toMillis(5));

            assertFalse(runner.isAlive(), "a cancelled run must stop waiting for the command"); //$NON-NLS-1$
            assertFalse(command.isAlive(), "and the command must not keep running"); //$NON-NLS-1$
        } finally {
            command.destroyForcibly();
        }
    }

    /**
     * A cancellation that arrives after the script is written and before the
     * client starts keeps the client from starting.
     */
    @Test
    void aRunCancelledBeforeTheCommandStartsDoesNotStartIt() {
        Path copied = dir.resolve("copied.sql"); //$NON-NLS-1$
        String cmd = "cp " + CMD_VARS.SCRIPT_PLACEHOLDER + ' ' + copied; //$NON-NLS-1$
        UiProgressReporter reporter = mock(UiProgressReporter.class);
        try {
            new RunScriptExternal(SCRIPT, reporter, cmd, () -> {},
                    file -> new FilterOutputStream(Files.newOutputStream(file)) {

                @Override
                public void close() throws IOException {
                    super.close();
                    Thread.currentThread().interrupt();
                }
            }).run();

            // the console shows the command line only when the command starts
            verify(reporter, never()).writeMessage(anyString());
            assertFalse(Files.exists(copied), "a cancelled run must not start the command"); //$NON-NLS-1$
        } finally {
            Thread.interrupted();
        }
    }

    /**
     * The path of the script stays one argument when the temporary directory
     * has a space in it, as a Windows profile of a user named with two words
     * does.
     */
    @Test
    void aScriptPathWithASpaceReachesTheCommandWhole() throws IOException {
        Path spaced = Files.createDirectory(dir.resolve("temp dir")); //$NON-NLS-1$
        Path copied = dir.resolve("copied.sql"); //$NON-NLS-1$
        String saved = System.getProperty(TMPDIR);
        System.setProperty(TMPDIR, spaced.toString());
        try {
            run("cp " + CMD_VARS.SCRIPT_PLACEHOLDER + ' ' + copied, Files::newOutputStream); //$NON-NLS-1$
        } finally {
            System.setProperty(TMPDIR, saved);
        }

        assertEquals(SCRIPT, Files.readString(copied, StandardCharsets.UTF_8),
                "the command must get the script by its whole path"); //$NON-NLS-1$
    }

    /**
     * Bytes allocated so far, read through the JDK's own extension of the
     * thread bean, which the platform class loader sees.
     */
    private static long allocatedBytes(String counter) throws ReflectiveOperationException {
        Class<?> bean = ClassLoader.getPlatformClassLoader()
                .loadClass("com.sun.management.ThreadMXBean"); //$NON-NLS-1$
        return (long) bean.getMethod(counter).invoke(ManagementFactory.getThreadMXBean());
    }

    /**
     * The child process of this JVM that runs the named program, once it has
     * started.
     */
    private static ProcessHandle startedChild(String program) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Optional<ProcessHandle> child = ProcessHandle.current().children()
                    .filter(handle -> handle.info().command()
                            .filter(command -> command.endsWith('/' + program)).isPresent())
                    .findFirst();
            if (child.isPresent()) {
                return child.get();
            }
            Thread.sleep(20);
        }
        throw new AssertionError(program + " did not start"); //$NON-NLS-1$
    }

    private static void run(String cmd, RunScriptExternal.ScriptOutput output) {
        new RunScriptExternal(SCRIPT, mock(UiProgressReporter.class), cmd, () -> {}, output).run();
    }

    /**
     * Counts the bytes written to it and keeps none of them.
     */
    private static final class CountingStream extends OutputStream {

        private long count;

        @Override
        public void write(int b) {
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            count += len;
        }
    }

    /**
     * A file as a full disk leaves it: every write fails.
     */
    private static final class FailingStream extends OutputStream {

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            throw new IOException("injected write failure"); //$NON-NLS-1$
        }
    }
}
