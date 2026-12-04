# Group foundation — stage 1

Base commit: `1b9a5841de3477e7bad520f9e5ac448b9f2cc106` (37.6).

This stage adds ownership and catalog foundations. It does not expose a complete group-budget workflow to the mobile application.

## Included

- An account has exactly one owner scope: a personal user or a budget group. A group-owned account does not belong to the group's owner personally.
- Group categories have their own owner scope. They are distinct from personal categories and legacy global templates.
- Groups have an optimistic-lock version for subsequent version-aware lifecycle operations.
- Memberships have `MEMBER` or `ADMIN` roles. Ownership remains exclusively in `budget_group.owner_id`; there is no second, potentially contradictory `OWNER` membership flag.
- Creating a group creates independent default categories in the same transaction. Personal registration and group creation use one immutable Java template catalog.
- Migration V25 adds default categories to existing groups. It preserves personal categories, including customized names, UUIDs and default keys.
- A group's default key is unique within that group. The same template key is allowed in other groups and personal catalogs.
- Private account/category queries remain private. Group categories cannot be deleted through the personal category service, even by the group's owner.

## Migration

V25 is additive. Do not edit or remove previously applied migration files.

Existing accounts remain personal; they are not automatically transferred to groups. Existing sharing associations and memberships are preserved. Existing membership rows receive `MEMBER`; their group's owner is still recognized through the existing owner relation.

The account scope check rejects both an ownerless account and an account with simultaneous personal and group owners. Legacy global category templates remain supported.

Unused group categories are removed when an empty group is deleted. A group-owned account prevents accidental group deletion through its foreign key. Complete archival and deletion rules are implemented in a subsequent lifecycle stage.

Flyway applies V25 through the project's existing startup migration configuration. This stage does not require manually changing production data.

## Compatibility and remaining stages

The existing mobile client's private sync remains unchanged. It still rejects shared-budget payloads; the new group-budget client and APIs are not enabled by this foundation.

The model factories and repository methods for group-owned accounts are internal building blocks. The current personal account APIs deliberately do not grant access to such accounts. They must not be used as a substitute for the forthcoming permission-aware group APIs.

This stage does not yet implement:

- administrative role management endpoints or the two per-participant operation permissions;
- group-account financial write endpoints, initial-balance corrections or cross-scope operation moves;
- creator metadata, the durable event journal, access periods and retained group projections;
- late offline event disclosure and snapshots;
- group archival, ownership transfer, subscription enforcement or purchase verification;
- mobile group screens, cached group reads, combined-budget deduplication or group conflicts.

These features must follow the agreed product model. Existing legacy group-sharing behavior has not been presented as the completed new model.

## Verification

New tests:

- `GroupOwnershipTest`: personal/group ownership, global-category distinction, invalid owners, role defaults and stable template keys.
- `PostgresGroupFoundationIntegrationTest`: independent catalogs, private-query and sync isolation, private API protection, SQL ownership constraints, default-key uniqueness, role persistence and empty-group deletion.
- `PostgresGroupFoundationMigrationTest`: builds a V24 database with existing personal accounts, customized categories, an expense, a group and sharing. Applies V25 and verifies unchanged personal rows and serialized sync payloads, preserved sharing and ownership, and correct group defaults.

Run the backend's normal full suite with Docker available for Testcontainers:

```bash
./mvnw test
```

A successful local run is required before deployment. No deployment is performed by this patch.

Validation for this patch: 375 tests, 0 failures, 0 errors, 0 skipped; 16 tests added.
The execution environment used PostgreSQL 17.12 directly rather than Docker.
Only `PostgresTestConfig` in a separate validation copy was adapted to supply the
local JDBC connection. All production code and all test bodies were identical to
this patch. The shipped Testcontainers configuration is unchanged.
