package dev.hoori.regit;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;
import static dev.hoori.regit.RemoteException.Reason.*;
import static java.net.http.HttpRequest.BodyPublishers;

/** Stateless smart HTTP v0. Supply a configured HttpClient for authentication, TLS and routing. */
public final class SmartHttpRemote extends SmartRemote {
    private final HttpCredentials credentials;
    private final boolean ownsClient;
    private final URI base;
    private final HttpClient client;

    public SmartHttpRemote(URI repository, HttpClient client) {
        this(repository, Objects.requireNonNull(client), null);
    }

    static URI parse(String url) throws IOException {
        try {
            URI uri = URI.create(url);
            if (valid(uri)) return uri;
        } catch (IllegalArgumentException ignored) { /* Keep any embedded credentials out of diagnostics. */ }
        throw new IOException("Expected an HTTP(S) repository URL without credentials, query or fragment");
    }

    private static boolean valid(URI uri) {
        return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) && uri.getHost() != null
                && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null;
    }

    SmartHttpRemote(URI repository, HttpClient client, HttpCredentials credentials) {
        if (!valid(repository)) throw new IllegalArgumentException("Expected an HTTP(S) repository URL");
        base = URI.create(repository.toString().replaceFirst("/+$", "") + "/");
        if (credentials != null) {
            if (client != null && client.followRedirects() != HttpClient.Redirect.NEVER)
                throw new IllegalArgumentException("HTTP credentials require redirects to be disabled");
            if (!base.getScheme().equals("https") && !Set.of("localhost", "127.0.0.1", "[::1]").contains(base.getHost()))
                throw new IllegalArgumentException("HTTP credentials require HTTPS or a loopback address");
        }
        this.credentials = credentials;
        ownsClient = client == null;
        this.client = ownsClient ? HttpClient.newHttpClient() : client;
    }

    @Override public void close() {
        if (ownsClient) client.close();
    }

    private HttpRequest.Builder request(String path) throws IOException {
        URI endpoint = base.resolve(path);
        var builder = HttpRequest.newBuilder(endpoint);
        if (credentials != null) builder.header("Authorization", credentials.authorization(endpoint));
        return builder;
    }

    private InputStream send(HttpRequest request, String type) throws IOException {
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() == 200 && response.headers().firstValue("Content-Type")
                    .orElse("").split(";", 2)[0].equalsIgnoreCase(type)) return response.body();
            response.body().close();
            var reason = switch (response.statusCode()) {
                case 401, 403, 407 -> AUTHENTICATION;
                case 404 -> REJECTED;
                default -> PROTOCOL;
            };
            throw new RemoteException(reason, "Unexpected smart HTTP response (" + response.statusCode() + ")");
        } catch (RemoteException e) {
            throw e;
        } catch (IOException e) {
            throw new RemoteException(CONNECTION, "Smart HTTP connection failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP request interrupted", e);
        }
    }

    @Override Advertisement discover(String service) throws IOException {
        String type = "application/x-" + service + "-advertisement";
        var request = request("info/refs?service=" + service).header("Accept", type).build();
        try (var in = new BufferedInputStream(send(request, type))) {
            if (!("# service=" + service).equals(responsePacket(in)) || responsePacket(in) != null)
                throw new RemoteException(PROTOCOL, "Invalid service greeting");
            return advertisement(in);
        }
    }

    @Override InputStream rpc(String service, byte[] data, Path pack) throws IOException {
        var body = pack == null ? BodyPublishers.ofByteArray(data) : BodyPublishers.ofFile(pack);
        String type = "application/x-" + service;
        var request = request(service).header("Content-Type", type + "-request")
                .header("Accept", type + "-result").POST(body).build();
        return new BufferedInputStream(send(request, type + "-result"));
    }
}
