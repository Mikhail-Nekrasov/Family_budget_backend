package fi.haagahelia.accounting.service;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public class GroupVersionConflictException extends ResponseStatusException {
    private final Object serverVersion;
    private final boolean serverDeleted;
    public GroupVersionConflictException(Object serverVersion) { this(serverVersion, false); }
    public GroupVersionConflictException(Object serverVersion, boolean serverDeleted) {
        super(HttpStatus.CONFLICT, "The group record has changed. Compare the current server version before retrying.");
        this.serverVersion = serverVersion;
        this.serverDeleted = serverDeleted;
    }
    public boolean isServerDeleted() { return serverDeleted; }
    public Object getServerVersion() { return serverVersion; }
}
