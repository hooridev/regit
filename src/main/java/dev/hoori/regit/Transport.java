package dev.hoori.regit;

import java.io.IOException;
import java.net.http.HttpClient;
import java.util.Objects;

/** Per-operation transport settings. Never written to Git config. */
record Transport(HttpClient client, HttpCredentials credentials, SshTransport ssh) {
    static final Transport DEFAULTS = new Transport(null, null, null);

    Transport withClient(HttpClient client) { return new Transport(Objects.requireNonNull(client), credentials, ssh); }
    Transport withCredentials(HttpCredentials provider) { return new Transport(client, Objects.requireNonNull(provider), ssh); }
    Transport withSsh(SshTransport transport) { return new Transport(client, credentials, Objects.requireNonNull(transport)); }

    SmartRemote open(Remote remote) throws IOException {
        if (remote.isHttp()) return new SmartHttpRemote(SmartHttpRemote.parse(remote.url()), client, credentials);
        if (ssh == null) throw new RemoteException(RemoteException.Reason.CONNECTION, "Configure an SSH transport for this remote");
        return new SshRemote(SshRemote.parse(remote.url()), ssh);
    }
}
