package dev.agentic.sdlc.cli;

import dev.agentic.sdlc.server.ApiServer;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Path;
import java.util.concurrent.Callable;

/** {@code sdlc serve}: starts the web console (REST API plus the bundled Angular UI) on localhost. */
@Command(name = "serve", description = "Start the web console (Angular UI + REST API) for live demos.")
public final class ServeCommand implements Callable<Integer> {
    @ParentCommand SdlcCli root;

    @Option(names = "--port", defaultValue = "8090", description = "HTTP port (default 8090)")
    int port;

    @Option(names = "--ui-dir", description = "Serve the UI from this folder instead of the copy bundled in the jar (for UI development)")
    Path uiDir;

    /**
     * Starts the server and blocks until Ctrl+C.
     *
     * @return 0
     * @throws Exception if the port cannot be bound
     */
    @Override
    public Integer call() throws Exception {
        ApiServer server = new ApiServer(root.home(), port, uiDir);
        server.start();
        System.out.println("Agentic SDLC console: http://localhost:" + port + "/");
        System.out.println("API:                  http://localhost:" + port + "/api/health");
        System.out.println("Press Ctrl+C to stop.");
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
        Thread.currentThread().join();
        return 0;
    }
}
