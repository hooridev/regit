package dev.hoori.regit;

import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.util.regex.Pattern;
import static dev.hoori.regit.SshTransport.*;

/** A single SSH service channel covers both advertisement and request. */
final class SshRemote extends SmartRemote {
    private static final Pattern SCP = Pattern.compile("(?:(?<user>[^@/:]+)@)?(?<host>\\[[^]]+]|[^@/:]+):(?<path>.+)");
    private final Endpoint endpoint;
    private final SshTransport transport;
    private Session session;
    private InputStream input;
    private boolean sent;

    SshRemote(Endpoint endpoint, SshTransport transport) {
        this.endpoint = endpoint;
        this.transport = transport;
    }

    static boolean matches(String url) {
        if (url.startsWith("ssh://")) return true;
        if (url.startsWith("file:") || url.contains("://") || url.matches("^[a-zA-Z]:[/\\\\].*")) return false;
        return SCP.matcher(url).matches();
    }

    static Endpoint parse(String url) throws IOException {
        try {
            if (url.startsWith("ssh://")) {
                var uri = URI.create(url);
                if (uri.getQuery() != null || uri.getFragment() != null || uri.getHost() == null)
                    throw new IOException("Invalid SSH repository address");
                return new Endpoint(uri.getUserInfo(), host(uri.getHost()), uri.getPort(), uri.getPath());
            }
            var scp = SCP.matcher(url);
            if (scp.matches()) return new Endpoint(scp.group("user"), host(scp.group("host")), -1, scp.group("path"));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid SSH repository address");
        }
        throw new IOException("Invalid SSH repository address");
    }

    private static String host(String name) {
        return name.startsWith("[") ? name.substring(1, name.length() - 1) : name;
    }

    @Override Advertisement discover(String service) throws IOException {
        session = transport.open(endpoint, service.equals("git-upload-pack") ? Service.UPLOAD_PACK : Service.RECEIVE_PACK);
        input = new BufferedInputStream(session.input());
        try {
            return advertisement(input);
        } catch (IOException failure) {
            // A failed login produces EOF. Prefer the transport's specific diagnostic.
            var failed = session;
            session = null;
            try { failed.close(); }
            catch (IOException error) { error.addSuppressed(failure); throw error; }
            throw failure;
        }
    }

    @Override InputStream rpc(String service, byte[] request, Path pack) throws IOException {
        sent = true;
        try (var out = session.output()) {
            if (pack != null) Files.copy(pack, out);
            else out.write(request);
        }
        return input;
    }

    @Override public void close() throws IOException {
        if (session == null) return;
        try (var channel = session) {
            if (!sent) {
                try (var out = channel.output()) { PacketLines.flushPacket(out); }
            }
        }
    }
}
