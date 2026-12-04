# Personal-account sharing: periods and retained history (stage 7)

This stage builds on stages 1–6. It changes backend APIs and database storage;
there are no mobile screens or subscription changes in this patch.

## Disclosure boundaries

A personal account remains the property of its original owner. Only that owner,
while a member of the destination group, can open access. Each group has separate
access periods, permission grants and disclosed operation snapshots. The initial
permission is read-only. Existing per-member operation permission APIs remain
available; posting financial changes through a shared-account group context is a
later stage.

By default, the group receives operations created during an access period. The
editable transaction date is not a disclosure timestamp. Operations created
before sharing are excluded. Explicitly revealing the entire history requires
confirmation and cannot retract previously disclosed data. Closing and reopening
creates another period, preserves disclosed history and resets member grants.
Without explicit full disclosure, operations created in the gap remain private.

Closing access hides the balance immediately. The group reads retained operation
snapshots, not the owner's current private rows. Subsequent out-of-period changes
do not replace those snapshots. Independent fields changed during a later access
period are applied without importing private field changes from the gap.
Deletion is represented by a retained tombstone, available with `includeDeleted`.
A group with disclosed financial history cannot be deleted, including when all
its disclosed operations have subsequently been deleted.

An owner's membership removal closes that group's access without affecting other
groups. The owner can revoke access without membership. New members may read
retained history; they do not regain access to closed balances.

No balance is stored in sharing snapshots or sharing metadata journal events.
Live balance is returned only while the source account exists and access is open
and its owner is still a member. Source account names and icons are frozen after
closure. The persistent share survives deletion of an empty source account.

## Timestamp protocol boundary

The existing mobile sync commands do not carry a trustworthy *event-time field*
for each creation, edit and deletion. Reusing the editable operation date or the
server receipt time would contradict the agreed model. This stage therefore:

- records known direct online server mutations with the server event time;
- preserves old data with unknown creation times;
- captures legacy personal sync mutations with unknown event times, keeping them
  private unless the owner explicitly reveals all history;
- flushes personal sync mutations before leaving the transaction-local sync
  context so delayed ORM writes are not accidentally treated as online events.

The next protocol stage must carry the phone's creation/change/deletion event
times, retain them in retryable commands and bind them to accepted mutations.
Then publication can include delayed events from an already closed access period.
This patch does **not** implement that mobile protocol or claim that legacy
mobile offline events are automatically published correctly. It does not change
the existing private sync request hash, response receipts or client DTOs.

## REST API

All paths below start with `/api/groups/{groupId}/shared-accounts`.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/` | List active and retained closed shares for a group member |
| POST | `/source-accounts/{accountId}/commands/{commandId}` | Open, reopen or explicitly disclose full history; source owner only |
| POST | `/{shareId}/close/commands/{commandId}` | Revoke access; source owner, including after departure |
| GET | `/{shareId}/operations` | Read retained per-account operation projections |

Opening request:

```json
{
  "expectedVersion": null,
  "revealAllHistory": false,
  "confirmDisclosure": false
}
```

On an existing share, supply its returned `version`. Use the same command UUID
and body to retry after a lost response. Reusing a UUID for a different request
fails with HTTP 409. A stale sharing version also returns 409. Full disclosure
requires both boolean flags to be true. Closing has no request body.

`operations` supports `page`, `size` (1–100) and `includeDeleted` (default false).
Each result contains `entityType`, `syncId`, `sourceVersion`, projection
`revision`, `deleted` and the disclosed `data`. Pagination includes a total count;
there is no mobile delta checkpoint protocol for these projections yet.

Transfer projections show only the amount and direction belonging to the selected
shared account. The counterparty is the generic `PERSONAL_ACCOUNT`; the other
account's identifier, name, currency, amount and balance are withheld. Pairing
both projections when both endpoints are visible is left to the later group
finance integration.

Personal default categories map to the group's default category by `defaultKey`,
ignoring a personal rename. Group names, language overrides, colors and icons are
returned. A default category used by disclosed operations cannot be deleted.
Custom personal category names and owner labels are retained as operation
metadata; they are not inserted into the group category catalog.

## Legacy routes and migration

The old `/api/groups/{groupId}/accounts` routes continue to list currently open
legacy grants. Their entries route now reads the retained projection with the
same creation-time boundary, including after closure. It no longer reads all
current entries from the source account. Legacy unversioned reopening is rejected;
use the versioned API above.

Migration V30 initializes an access boundary for existing grants. It does not
silently publish all old history or invent creation times. Existing personal
account balances, operations, sync payloads and receipts are preserved. Owners
can explicitly reveal existing history through the new API.

Storage is split into persistent shares, access periods, internal source events,
explicit disclosure seeds and group-facing retained projections. Transfer source
events are internal data; only sanitized projections may be returned publicly.
The internal event stream is used to rebuild projection state in accepted server
order while filtering events by disclosure periods. It is not a public group
financial journal. Event retention/compaction should be designed with the delayed
event protocol before production rollout.

## Validation

Automated integration tests cover disclosure boundaries, confirmation,
idempotency, stale reopen rejection, closing, gap edits, multiple groups,
membership departure, new readers, transfers, category mapping, deletion,
legacy sync withholding and migration from V29. Run the normal backend suite:

```bash
./mvnw test
```
