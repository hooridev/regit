package dev.hoori.regit;

import java.io.IOException;

/** An actionable remote failure. Local storage errors remain ordinary IOExceptions. */
public final class RemoteException extends IOException {
    public enum Reason { AUTHENTICATION, CONNECTION, NON_FAST_FORWARD, STALE_LEASE, REJECTED, PROTOCOL }

    private final Reason reason;

    public RemoteException(Reason reason, String message) { this(reason, message, null); }

    public RemoteException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason reason() { return reason; }
}
