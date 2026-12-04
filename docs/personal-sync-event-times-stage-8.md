# Personal financial event times (stage 8)

Apply after stage 7. This is a backend protocol patch; the installed mobile client
continues using its existing API until a later client update supplies event times.
It does not add group screens, shared-account group writes or subscription logic.

## Why a separate protocol

The editable operation `dateTime` is not its creation time. A delayed request's
server receipt time is not its event time either. The timed API binds one phone
event and its timestamps to one idempotent financial command. Existing routes,
request hashes and completed receipts remain unchanged.

The account owner may send timed financial commands for their own personal
accounts while those accounts are shared. Membership or another participant's
grant never permits queued personal writes. Group-owned accounts still require
the online group API. Untimed legacy commands retain their existing restrictions
for currently shared accounts and are not silently upgraded to timed events.

## Routes and request body

The following routes support the same financial mutations, sync IDs, expected
versions, validation and account-version responses as their untimed counterparts:

| Method | Route | Mutation |
| --- | --- | --- |
| POST | `/api/sync/timed/entries/{commandId}` | Create income or expense |
| PUT | `/api/sync/timed/entries/{commandId}` | Edit or recover income or expense |
| POST | `/api/sync/timed/entries/{commandId}/delete` | Delete income or expense |
| POST | `/api/sync/timed/transfers/{commandId}` | Create transfer |
| PUT | `/api/sync/timed/transfers/{commandId}` | Edit or recover transfer |
| POST | `/api/sync/timed/transfers/{commandId}/delete` | Delete transfer |

Wrap the existing mutation DTO without changing its fields:

```json
{
  "mutation": {
    "syncId": "11111111-1111-4111-8111-111111111111",
    "title": "Lunch",
    "type": "EXPENSE",
    "amount": 12.5,
    "dateTime": "2026-12-03T12:00:00",
    "description": "",
    "accountSyncId": "22222222-2222-4222-8222-222222222222",
    "categorySyncId": "33333333-3333-4333-8333-333333333333"
  },
  "eventTime": {
    "createdAt": "2026-12-03T10:00:00Z",
    "occurredAt": "2026-12-03T10:00:00Z"
  }
}
```

Both wrapper fields are required. `occurredAt` is the event time on the phone and
is required for every mutation. Creation also requires `createdAt`, equal to
`occurredAt`: the creation request represents the original creation event, not a
collapsed creation plus later edits. Edits and deletions may omit `createdAt`;
the server retains the already accepted origin. If repeated, it must match that
origin. Values are UTC instants, normalized to PostgreSQL microsecond precision
before hashing. When both values are present, occurrence cannot precede creation.

The command's successful financial response has an additional `eventTime` object,
including the canonical accepted `createdAt` (possibly null for legacy data) and
this command's `occurredAt`. A no-op retry/deletion does not invent an additional
source event. Creation metadata identifying the author and server recording time
remains separate from the phone's event timestamp.

`GET /api/sync/timed/creation-times/{entityType}/{syncId}` returns the canonical
creation timestamp to the personal owner. `entityType` is `ENTRY` or `TRANSFER`.
Deleted operations can be resolved through their owner's tombstone. Other users,
including group readers, receive 404. Group-owned records are excluded.

## Disclosure and late arrival

The stage-7 projection now consumes accepted timed financial events. A creation
inside an access period can be published even when received after closure. An
edit or deletion performed inside that period can likewise update retained
history after closure. Half-open access intervals use `[openedAt, closedAt)`.

Creation outside the access periods remains private unless the owner explicitly
reveals the history. Out-of-period edits/deletions do not overwrite retained
group values. Reopening retains earlier history; field deltas prevent later
public edits from importing private field changes from the gap. Transfers still
use sanitized per-account projections, hiding an unavailable counterpart.

Projection updates follow accepted server order and the existing version checks;
phone time determines period eligibility, not which competing version wins.
A conflicting mutation publishes nothing and creates no successful receipt.
A subsequent edited version defeating a competing deletion can restore the
personal operation, preserving its original author and recording metadata.

As agreed, phone clock accuracy is the user's accepted risk. The backend does
not substitute receipt time, apply a clock correction or require confirmation
for unusual clock differences. Client timestamps are not proof of historical
authenticity. Already disclosed history is not retroactively made private.

## Compatibility and unknown historical origins

Migration V31 changes trigger behavior without rewriting private payloads,
operation origins, previous source events or completed command receipts.
An unknown legacy origin remains unknown. Supplying a guessed `createdAt` on an
edit returns 409; omitting it allows the personal edit but does not make the old
creation eligible for automatic disclosure. Explicit full-history disclosure
remains available under the stage-7 confirmation rules.

Retry the same route, command UUID, mutation and event times after a lost response.
Changing a time is a different command body and returns 409 for a reused UUID.
An old untimed command cannot acquire timing by replaying its UUID on the new API.
Failed commands do not persist timing or partial financial changes. Transaction
context is restored on completion, including failure cleanup where PostgreSQL
allows it, and rolls back with a failed transaction.

## Remaining client integration

The mobile database and queue must preserve original creation times and a
separate immutable occurrence time for each queued creation, edit and deletion.
They must not replace event time with sync/retry time or collapse a creation and
later edits into one falsely timestamped event. Lifecycle events needed by groups
must not disappear merely because a locally created record was later deleted.
Existing untimed queued commands must retain their original route, UUID and body.

This patch does not change mobile code, automatically publish the old mobile
queue, or add timed account/category appearance and metadata commands. Those
metadata paths retain their existing behavior; they are outside this financial
event protocol. Group account management, full-history disclosure and revocation
remain explicit online operations.

Run validation with Docker available:

```bash
./mvnw test
```
