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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.concurrent.atomic.AtomicReference;

import org.pgcodekeeper.core.reporter.IProgressReporter;

import ru.taximaxim.codekeeper.ui.Log;
import ru.taximaxim.codekeeper.ui.consoles.UiProgressReporter;
import ru.taximaxim.codekeeper.ui.localizations.Messages;

final class StdStreamRedirector {

    private final IProgressReporter reporter;
    private volatile boolean isDestroyed = false;

    public StdStreamRedirector(IProgressReporter reporter) {
        this.reporter = reporter;
    }

    private class StdStreamRedirectorWorker implements Runnable {

        private final BufferedReader in;

        StdStreamRedirectorWorker(InputStream in) {
            this.in = new BufferedReader(new InputStreamReader(in));
        }

        @Override
        public void run() {
            try {
                for (String line; (line = in.readLine()) != null;) {
                    reporter.writeError(line);
                }
            } catch(IOException ex) {
                if (isDestroyed) {
                    // the process was destroyed by us, exit silently
                    return;
                }
                throw new IllegalStateException(Messages.StdStreamRedirector_error_reading_std.formatted(
                        ex.getLocalizedMessage()), ex);
            }
        }
    }

    /**
     * Launches a process, redirects its stderr into {@link UiProgressReporter}
     * and blocks until the process finishes and its stderr is consumed.
     *
     * <p>Output. Stdout goes nowhere. Nothing reads it, and a client that
     * echoes what it runs, as {@code psql -e} does, prints as much as the
     * script it was given.</p>
     *
     * <p>Cancellation. A thread interrupted before the start does not start
     * the process. An interrupt during the wait destroys the process, so a
     * cancelled run does not go on to finish the migration. The interrupt
     * stays set on return.</p>
     *
     * @param pb process to start
     * @throws IOException if the process cannot start, exits with an error
     *         or its stderr cannot be read
     */
    public void launchAndRedirect(ProcessBuilder pb) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        String cmd = String.join(" ", pb.command()); //$NON-NLS-1$
        Log.log(Log.LOG_INFO, cmd);
        reporter.writeMessage(cmd);

        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        boolean interrupted = false;
        try (InputStream err = p.getErrorStream()) {
            Thread redirectorThread = new Thread(new StdStreamRedirectorWorker(err));
            AtomicReference<Throwable> lastException = new AtomicReference<>();
            redirectorThread.setUncaughtExceptionHandler((t1, e) -> {
                lastException.set(e);
                isDestroyed = true;
                p.destroy();
            });
            redirectorThread.start();

            try {
                p.waitFor();
            } catch (InterruptedException ex) {
                interrupted = true;
                isDestroyed = true;
                p.destroy();
                try {
                    // wait for destroy to get the exitValue()
                    p.waitFor();
                } catch (InterruptedException ex2) {
                    throw new IOException(
                            Messages.StdStreamRedirector_wait_destroy_interrupted_unexpectedly.formatted(
                                    ex2.getLocalizedMessage()), ex2);
                }
            }
            int exitValue = p.exitValue();

            try {
                redirectorThread.join();
            } catch (InterruptedException ex) {
                throw new IOException(
                        Messages.StdStreamRedirector_wait_thread_interrupted_unexpectedly.formatted(
                                ex.getLocalizedMessage()), ex);
            }
            reporter.writeMessage(Messages.stdStreamRedirector_completed_with_code.formatted(pb
                    .command().get(0), exitValue));

            if (!isDestroyed && 0 != exitValue) {
                throw new IOException(Messages.StdStreamRedirector_process_returned_with_error.formatted(exitValue));
            }

            if (lastException.get() != null) {
                throw new IOException(Messages.StdStreamRedirector_error_reading_std_external.formatted(
                        lastException.get().getLocalizedMessage()), lastException.get());
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
