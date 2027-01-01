package sendmoney.server;

import java.io.IOException;

// Runs the worker as a separate program, so crashing it is a real crash: it can't finish or save anything.
class WorkerProcess {
    private Process process;

    synchronized boolean isRunning() {
        return process != null && process.isAlive();
    }

    // Uses the same Java and the same classes as this server.
    synchronized void start() throws IOException {
        if (isRunning()) return;
        process = new ProcessBuilder(
                System.getProperty("java.home") + "/bin/java",
                "-cp", System.getProperty("java.class.path"),
                "sendmoney.SendMoneyWorker").inheritIO().start();
    }

    // Kills the worker, like `kill -9`, and waits until it's gone.
    synchronized void crash() {
        if (isRunning()) process.destroyForcibly().onExit().join();
    }
}
