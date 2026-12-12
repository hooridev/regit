package dev.hoori.regit;

import java.net.http.HttpClient;

/** Immutable options for {@link Repository#fetch(Remote, FetchOptions)}. */
public final class FetchOptions {
    private static final FetchOptions DEFAULTS = new FetchOptions(false, Transport.DEFAULTS);

    private final boolean prune;
    private final Transport transport;

    private FetchOptions(boolean prune, Transport transport) {
        this.prune = prune;
        this.transport = transport;
    }

    public static FetchOptions defaults() { return DEFAULTS; }

    /** Remove local remote-tracking branches that no longer exist on the remote ({@code git fetch --prune}). */
    public FetchOptions prune() { return new FetchOptions(true, transport); }

    /** Supply a custom {@link HttpClient} for HTTP(S) remotes. */
    public FetchOptions httpClient(HttpClient client) {
        return new FetchOptions(prune, transport.withClient(client));
    }

    boolean isPrune() { return prune; }
    Transport transport() { return transport; }

    /** Supply HTTP authorization for discovery and data transfer. */
    public FetchOptions credentials(HttpCredentials provider) {
        return new FetchOptions(prune, transport.withCredentials(provider));
    }

    /** Use an application-supplied SSH transport for SSH remotes. */
    public FetchOptions ssh(SshTransport transport) {
        return new FetchOptions(prune, this.transport.withSsh(transport));
    }
}
