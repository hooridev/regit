package dev.hoori.regit.ssh;

import dev.hoori.regit.RemoteException;
import dev.hoori.regit.SshTransport;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static dev.hoori.regit.RemoteException.Reason.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Non-interactive OpenSSH transport. Requires an ssh executable and a trusted host key. */
public final class OpenSsh implements SshTransport {
    private final Path config;

    private OpenSsh(Path config) { this.config = config; }

    /** Use OpenSSH's normal configuration, including its identity files and agent. */
    public static OpenSsh defaults() { return new OpenSsh(null); }

    /** Provide a dedicated SSH client configuration file. */
    public static OpenSsh withConfig(Path file) { return new OpenSsh(file.toAbsolutePath()); }

    @Override public Session open(Endpoint endpoint, Service service) throws IOException {
        var args = new ArrayList<>(List.of("ssh", "-T", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
                "-o", "ClearAllForwardings=yes"));
        if (config != null) Collections.addAll(args, "-F", config.toString());
        if (endpoint.user() != null) Collections.addAll(args, "-l", endpoint.user());
        if (endpoint.port() != -1) Collections.addAll(args, "-p", Integer.toString(endpoint.port()));
        String command = switch (service) {
            case UPLOAD_PACK -> "git-upload-pack";
            case RECEIVE_PACK -> "git-receive-pack";
        };
        // OpenSSH sends a single string to the login shell. Quote the path as one literal shell word.
        Collections.addAll(args, "--", endpoint.host(), command + " '" + endpoint.path().replace("'", "'\\''") + "'");
        var builder = new ProcessBuilder(args);
        builder.environment().put("LC_ALL", "C");
        try { return new Channel(builder.start()); }
        catch (IOException e) { throw new RemoteException(CONNECTION, "Cannot start OpenSSH", e); }
    }

    private static final class Channel implements Session {
        private final Process process;
        private final Thread drain;
        private String diagnostic = "";

        Channel(Process process) {
            this.process = process;
            // Do not block a large transfer on a full stderr pipe or retain arbitrary remote output.
            drain = Thread.startVirtualThread(() -> {
                try (var err = process.getErrorStream()) {
                    diagnostic = new String(err.readNBytes(8192), UTF_8);
                    err.transferTo(OutputStream.nullOutputStream());
                } catch (IOException ignored) { /* Channel closed. */ }
            });
        }

        @Override public InputStream input() { return process.getInputStream(); }
        @Override public OutputStream output() { return process.getOutputStream(); }

        @Override public void close() throws IOException {
            try {
                output().close();
                input().close();
                if (!process.waitFor(10, TimeUnit.SECONDS))
                    throw new RemoteException(CONNECTION, "OpenSSH did not exit");
                drain.join();
                int status = process.exitValue();
                if (status == 0) return;
                if (status != 255) throw new RemoteException(REJECTED, "Remote Git service failed (exit " + status + ")");
                if (diagnostic.contains("Permission denied") || diagnostic.contains("Authentication failed"))
                    throw new RemoteException(AUTHENTICATION, "SSH authentication failed");
                if (diagnostic.contains("Host key verification failed"))
                    throw new RemoteException(CONNECTION, "SSH host key verification failed");
                throw new RemoteException(CONNECTION, "SSH connection failed");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted while closing OpenSSH");
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        }
    }
}
