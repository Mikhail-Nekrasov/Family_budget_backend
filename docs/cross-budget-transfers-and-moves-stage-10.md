# Cross-budget transfers and entry moves (stage 10)

Apply after stage 9. This patch implements backend operations and their privacy
projections. Mobile forms and handling of the new partial-transfer response are
not part of this patch. Existing private records and completed receipts retain
their existing payloads; migration tests verify the unchanged legacy path.

## Transfer model

There is still one `Transfer` entity and one stable transfer UUID. A transfer
involving a personal account may carry a `bridge_group_id`: its original group
command context, separate from the ownership of either account. Existing transfers
between two group-owned accounts continue using the existing group finance API.
The cross-budget create route requires at least one personal account and a side
currently available in the selected group.

Supported combinations include personal ↔ group and personal ↔ personal, including
different personal owners. Creating requires permission to create own operations
on both accounts. Editing/deleting requires the appropriate own/other permission
on both original accounts; changed endpoints require permission there too. An
actor retains owner authority on their own personal account without sharing that
account's history or balance to the group. Owning a group does not provide owner
authority on another user's personal account.

Rights are checked in the selected group and cannot be combined across groups.
A transfer already disclosed through another group can be handled there if that
group provides the required access to both sides. A group-owned endpoint from a
different group cannot be used. Initially private transfers can be adopted into
the scoped API without recreating the financial operation or changing its author.
Original group context, once assigned, is immutable.

## Transfer API

Paths start with `/api/groups/{groupId}/cross-budget`.

| Method | Path | Operation |
| --- | --- | --- |
| GET | `/transfers` | Paged group-visible transfer projections |
| GET | `/transfers/{syncId}` | One group-visible transfer projection |
| POST | `/transfers/commands/{commandId}` | Create transfer |
| PUT | `/transfers/{syncId}/commands/{commandId}` | Edit or recover transfer |
| POST | `/transfers/{syncId}/delete/commands/{commandId}` | Delete with edit-wins-delete protection |

Create/edit request:

```json
{
  "syncId": "11111111-1111-4111-8111-111111111111",
  "expectedVersion": null,
  "fromAccountId": 1,
  "toAccountId": 2,
  "amount": 10,
  "targetAmount": 12.5,
  "dateTime": "2026-12-03T12:00:00",
  "description": "Transfer"
}
```

Creation requires a new sync ID, no expected version, positive source amount and,
for different currencies, a positive target amount. For matching currencies the
target may be omitted, but supplied amounts must match. Each side uses its own
currency precision. Edits require the current version; omitted amounts retain
their existing values. Common visible fields are compared with their disclosed
base to avoid importing private gap edits by an unrelated group edit. Archived
accounts cannot be used. Deletion body is `{"expectedVersion": 0}` with the real
base version.

The response contains `syncId`, `version`, original creator and recording metadata,
editable date, description, visible `legs` and deletion state. Each leg has its
account identity, name, currency, local amount, access state and deletion state.
There is no account balance in the response. A never-disclosed personal side is
omitted entirely: its ID, name, currency and amount are not substituted into the
other leg. Previously disclosed closed legs retain their permitted snapshot and
are marked inactive; they do not provide a current balance or fresh private data.

The list accepts `page`, `size` (1–100) and `includeDeleted`. Visibility is based on
retained group state, not solely on existence of a live private row. A private
owner deleting a transfer after closing access does not erase that group's
retained operation. Known deleted transfer history remains readable even after
an empty original account is deleted.

## Private reads and client integration

For cross-budget transfers involving another budget, personal REST reads, the web
transfer page and sync downloads mask the foreign side. Only the user's own side
has a real account identifier, amount and currency. The unavailable name is
`External account`. No foreign balance is exposed.

New one-sided sync payloads include `crossBudget` and `readOnly` and may have null
foreign identifiers/amounts/currencies. The mobile integration must display that
partial transfer instead of assuming both private accounts are locally available.
A personal user owning both endpoints retains their complete private transfer
view and existing personal authority. The group feature should be enabled in the
client together with this new payload support; installing this backend patch does
not add those client screens.

## Entry moves

`POST /api/groups/{groupId}/cross-budget/entries/{syncId}/move/commands/{commandId}`
accepts:

```json
{
  "expectedVersion": 0,
  "targetAccountId": 2,
  "categoryId": 3,
  "defaultKey": null
}
```

Both budgets must use the same currency, and the actor needs entry-change rights
on both accounts. Category selection belongs to the destination budget. For a
group destination select its category ID or a remaining default key. For a
personal destination use that owner's allowed custom category or a default key,
following the stage-9 selection rules. Specify only one category representation.

The same entry row, UUID, original author, creation origin and recording timestamp
are retained. The original account's financial effect is reversed and the target
account receives that effect exactly once. The entry's budget ownership and
category change in the same transaction. Original group creation times are
remembered so moving into a personal account does not pretend the move was a new
creation. Private sync visibility follows the new owner; no duplicate entry is
created to implement the move.

Group journal states are filtered. Moving into an unshared personal account does
not write its private name, balance or category to the group's journal. If another
participant's source projection differs from private source fields, the move is
rejected until the personal owner confirms it through their own authority. This
prevents a whole-record move from disclosing hidden gap values. Historical records
with unknown creators do not acquire an invented author; other-operation rights
are required where applicable.

Moves update open eligible personal projections, but do not rewrite another
group's already closed snapshot. They also mark group-owned financial history so
currency and opening balance remain frozen after activity, even if the operation
later moves away or a transfer is deleted.

## Transactions and recovery

Amounts, both balances, operation metadata, disclosure projections, journal and
receipt are one transaction. Retry with the same command UUID and body after a
lost response. Current permissions are checked before returning cached results.
Stale edits conflict; a stale delete cannot remove a newer edit. Complete private
transfer tombstones support an edit winning over deletion while preserving the
original creator and recording time. Recovery does not replay financial effects
twice. Missing original dependencies or changed original currency fail safely
instead of inventing historical state.

Migration V33 adds the context and recovery storage, extends scope validation,
preserves legacy private payloads, and remembers known online group entry origins.
It does not guess unknown phone creation times or rewrite previous receipts.

Validation includes API permissions/privacy, both transfer directions, different
currencies and owners, scope isolation, retention, moves for income and expense,
concurrent retries/edits/moves, rollback after journal failure and upgrade from V32.
Run with Docker available:

```bash
./mvnw test
```
