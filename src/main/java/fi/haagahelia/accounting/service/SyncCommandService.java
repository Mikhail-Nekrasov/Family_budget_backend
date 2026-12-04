package fi.haagahelia.accounting.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.repository.SyncCommandRepository;
import fi.haagahelia.accounting.repository.SyncCommandRepository.CompletedCommand;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class SyncCommandService {

    private final SyncCommandRepository syncCommandRepository;
    private final JsonMapper jsonMapper;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    public SyncCommandService(
            SyncCommandRepository syncCommandRepository,
            JsonMapper jsonMapper, org.springframework.jdbc.core.JdbcTemplate jdbc) {

        this.syncCommandRepository = syncCommandRepository;
        this.jsonMapper = jsonMapper;
        this.jdbc = jdbc;
    }

    @Transactional
    public CompletedCommand execute(
            Long userId,
            UUID commandId,
            String operation,
            Object normalizedRequest,
            int responseStatus,
            Supplier<?> action) {

        String requestHash = sha256(
            operation + "\n"
                + jsonMapper.writeValueAsString(normalizedRequest)
        );

        syncCommandRepository.lockUser(userId);

        var previous = syncCommandRepository.findCompleted(
            userId, commandId
        );

        if (previous.isPresent()) {
            CompletedCommand completed = previous.get();

            if (!operation.equals(completed.operation())
                    || !requestHash.equals(completed.requestHash())) {
                throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Command ID is already used for a different request"
                );
            }

            return completed;
        }

        boolean personal = !operation.startsWith("GROUP_");
        String previousTiming = null;
        if (personal) previousTiming = jdbc.queryForObject("SELECT current_setting('app.private_sync',TRUE)", String.class);
        if (personal) jdbc.queryForObject("SELECT set_config('app.private_sync','true',true)", String.class);
        Object response;
        try {
            response = action.get();
            if (personal && entityManager != null) entityManager.flush();
        } catch (RuntimeException failure) {
            if (personal) restoreAfterFailure("app.private_sync", previousTiming, failure);
            throw failure;
        }
        if (personal) restoreSetting("app.private_sync", previousTiming);

        CompletedCommand completed = new CompletedCommand(
            operation,
            requestHash,
            responseStatus,
            jsonMapper.writeValueAsString(response)
        );

        syncCommandRepository.saveCompleted(
            userId, commandId, completed
        );

        return completed;
    }

    private record TimedCommand(Object mutation, fi.haagahelia.accounting.api.dto.TimedPersonalSyncRequest.EventTime eventTime) {}

    @Transactional
    public CompletedCommand executePersonal(Long userId, UUID commandId, String operation, Object normalizedRequest,
            int status, fi.haagahelia.accounting.api.dto.TimedPersonalSyncRequest.EventTime eventTime,
            String entityType, UUID syncId, Supplier<?> action) {
        if (eventTime == null) return execute(userId, commandId, operation, normalizedRequest, status, action);
        var time = normalizeTime(eventTime, operation.startsWith("CREATE_"));
        return execute(userId, commandId, operation, new TimedCommand(normalizedRequest, time), status, () -> {
            var known = PersonalEventTimeQueryService.findOwned(jdbc, entityType, syncId, userId);
            if (!known.isEmpty() && time.createdAt() != null && !time.createdAt().equals(known.get(0).createdAt())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Creation time is immutable; unknown legacy creation times cannot be guessed");
            }
            String previous = jdbc.queryForObject("SELECT current_setting('app.personal_event',TRUE)", String.class);
            var context = jsonMapper.createObjectNode();
            context.put("entityType", entityType); context.put("syncId", syncId.toString());
            context.put("creation", operation.startsWith("CREATE_"));
            context.put("actorId", userId);
            context.put("occurredAt", time.occurredAt().toString());
            if (time.createdAt() != null) context.put("createdAt", time.createdAt().toString());
            jdbc.queryForObject("SELECT set_config('app.personal_event',?,true)", String.class, jsonMapper.writeValueAsString(context));
            Object result;
            try {
                result = action.get();
                entityManager.flush();
            } catch (RuntimeException failure) {
                restoreAfterFailure("app.personal_event", previous, failure);
                throw failure;
            }
            restoreSetting("app.personal_event", previous);
            ObjectNode response = jsonMapper.valueToTree(result);
            var origins = jdbc.queryForList("SELECT created_at FROM personal_event_origin WHERE entity_type=? AND sync_id=?", entityType, syncId);
            var accepted = jsonMapper.createObjectNode();
            Object created = origins.isEmpty() ? null : origins.get(0).get("created_at");
            if (created == null) accepted.putNull("createdAt");
            else accepted.put("createdAt", ((java.sql.Timestamp) created).toInstant().toString());
            accepted.put("occurredAt", time.occurredAt().toString());
            response.set("eventTime", accepted);
            return response;
        });
    }

    private void restoreSetting(String key, String previous) {
        jdbc.queryForObject("SELECT set_config(?,?,true)", String.class, key, previous == null ? "" : previous);
    }

    private void restoreAfterFailure(String key, String previous, RuntimeException failure) {
        try { restoreSetting(key, previous); }
        catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
    }

    private static fi.haagahelia.accounting.api.dto.TimedPersonalSyncRequest.EventTime normalizeTime(
            fi.haagahelia.accounting.api.dto.TimedPersonalSyncRequest.EventTime time, boolean creation) {
        var occurred = time.occurredAt(); var created = time.createdAt();
        if (occurred == null || (creation && created == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Event occurredAt is required; creation also requires createdAt");
        }
        var minimum = java.time.Instant.parse("0001-01-01T00:00:00Z");
        var maximum = java.time.Instant.parse("9999-12-31T23:59:59.999999Z");
        if (occurred.isBefore(minimum) || occurred.isAfter(maximum)
                || (created != null && (created.isBefore(minimum) || created.isAfter(occurred)))
                || (creation && !created.equals(occurred))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid creation or occurrence time for a single event");
        }
        return new fi.haagahelia.accounting.api.dto.TimedPersonalSyncRequest.EventTime(
            created == null ? null : created.truncatedTo(java.time.temporal.ChronoUnit.MICROS),
            occurred.truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    }

    ObjectNode withAccountVersionChanges(Object result, AccountVersionChanges accounts) {
        ObjectNode response = jsonMapper.valueToTree(result);
        response.set("accountVersionChanges", jsonMapper.valueToTree(accounts.afterFlush()));
        return response;
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            return HexFormat.of().formatHex(
                digest.digest(
                    value.getBytes(StandardCharsets.UTF_8)
                )
            );
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(
                "SHA-256 is unavailable",
                exception
            );
        }
    }
}