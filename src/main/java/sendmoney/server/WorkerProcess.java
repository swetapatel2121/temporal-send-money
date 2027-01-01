package sendmoney.server;

import sendmoney.SendMoneyWorker;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Path;

// Runs the worker as a separate program, so crashing it is a real crash: it's killed without a chance to
// finish or save anything.
class WorkerProcess {
    private final String temporalAddress;
    private final String bankUrl;
    private final Redirect output;

    private Process process;

    // output is where the worker's log goes.
    WorkerProcess(String temporalAddress, String bankUrl, Redirect output) {
        this.temporalAddress = temporalAddress;
        this.bankUrl = bankUrl;
        this.output = output;
    }

    synchronized boolean isRunning() {
        return process != null && process.isAlive();
    }

    // Starts the worker with the same Java and the same classes as this server. Does nothing if it's running.
    synchronized void start() throws IOException {
        if (isRunning()) return;
        ProcessBuilder worker = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                SendMoneyWorker.class.getName());
        worker.environment().put("TEMPORAL_ADDRESS", temporalAddress);
        worker.environment().put("BANK_URL", bankUrl);
        worker.environment().put("STARTED_BY_SERVER", "true");
        process = worker.redirectErrorStream(true).redirectOutput(output).start();
    }

    // Kills the worker, like `kill -9`, and waits until it's gone. Does nothing if it isn't running.
    synchronized void crash() throws InterruptedException {
        if (isRunning()) process.destroyForcibly().waitFor();
    }
}
