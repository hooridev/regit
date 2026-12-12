package dev.hoori.regit;

import java.io.*;

/** Opens an authenticated, host-verified SSH channel to the requested Git service. */
@FunctionalInterface
public interface SshTransport {
    enum Service { UPLOAD_PACK, RECEIVE_PACK }

    /** Port -1 uses the SSH configuration. SCP-style paths may be relative to the remote home. */
    record Endpoint(String user, String host, int port, String path) {
        public Endpoint {
            if (host == null || !host.matches("[a-zA-Z0-9_:][a-zA-Z0-9._:-]*")
                    || user != null && !user.matches("[a-zA-Z0-9_][a-zA-Z0-9._-]*")
                    || port != -1 && (port < 1 || port > 65535)
                    || path == null || path.isBlank() || path.startsWith("-") || path.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("Invalid SSH repository address");
        }
    }

    /** The service sends its v0 advertisement immediately. Closing the output signals end of request. */
    interface Session extends Closeable {
        InputStream input();
        OutputStream output();
    }

    Session open(Endpoint endpoint, Service service) throws IOException;
}
