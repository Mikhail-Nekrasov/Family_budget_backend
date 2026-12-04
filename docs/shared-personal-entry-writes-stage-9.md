# Shared personal income and expense writes (stage 9)

Apply after stage 8. This patch adds online, group-scoped writes for entries on
shared personal accounts. Group-owned finance APIs remain unchanged. Transfers
across personal/group budgets and moving an existing entry between budgets are
separate pending integration steps; this patch does not enable them implicitly.

## Authorization

The selected group must exist, both the actor and source account owner must still
be members, and access to the personal account must be open. The group's row lock
covers the authorization check, mutation, projection and journal commit. Permission
revocation and membership changes use the same group lock.

The account owner's explicit per-member flags apply independently:

- Own operations permits creation under the acting user's immutable authorship,
  plus editing/deleting that user's entries.
- Other operations permits editing/deleting another author's entries, not creating
  an entry on that author's behalf.
- Owning or administering the group does not grant writes to a personal account.
- Rights from different groups are never combined.
- Context-free private APIs cannot be used by a participant to bypass these rules.
- Replay requires current access and the relevant current permission, even when
  that user's successful command receipt already exists.

An operation remains owned by the personal account owner in private storage and
sync downloads; its creator is the acting participant. Subsequent editors do not
replace the creator or the original server recording time.

Editing/deleting also requires an already disclosed entry on this share. Knowing
an identifier and having the other-operations flag does not expose or authorize
previously hidden personal history. Closed shares cannot be edited.

## Categories

`GET /api/groups/{groupId}/shared-accounts/{shareId}/entry-categories` lists choices
for that account. It includes the group's remaining default keys and custom
personal categories already disclosed by this account in this group. The account
owner can also choose their undisclosed custom categories. Custom choices carry
an owner label; they are not added to the group-owned category catalog.

Selecting a default key resolves the owner's corresponding private default,
creating it if necessary. Personal renames do not replace the group's default
names. A custom category must belong to this source owner and be disclosed for
this exact share, unless the actor is the personal owner. Names alone never join
categories belonging to different users.

## Mutation API

All paths below start with
`/api/groups/{groupId}/shared-accounts/{shareId}`.

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/entries/commands/{commandId}` | Create income or expense |
| PUT | `/entries/{syncId}/commands/{commandId}` | Edit or recover an entry |
| POST | `/entries/{syncId}/delete/commands/{commandId}` | Delete with edit-wins-delete protection |

Create/edit body:

```json
{
  "syncId": "11111111-1111-4111-8111-111111111111",
  "expectedVersion": null,
  "title": "Lunch",
  "type": "EXPENSE",
  "amount": 12.5,
  "dateTime": "2026-12-03T12:00:00",
  "description": "",
  "categoryId": null,
  "defaultKey": "groceries"
}
```

Use a new UUID and no expected version on creation. On edits supply the version
from the disclosed operation, keep its sync ID and repeat the form's visible
values. Choose exactly one category representation on creation: a default key or
an allowed source personal category ID from the picker. On edits omitting both
keeps the existing category. A changed entry type requires a matching category.
The share fixes the account; there is no account-move field.

Deletion body is `{"expectedVersion": 0}` with the actual base version. An edit
wins over a stale competing deletion: deletion returns `deleted: false` and a
filtered server version. Competing edits return HTTP 409 with the disclosed
server projection. Responses and conflict states never return raw personal
source snapshots or account balances.

Repeat the same command UUID and body after a lost response. Changing the body or
selected share while reusing that UUID returns 409. Authorization is checked again
before replay. Financial writes, retained projection updates, the selected group's
financial journal and successful receipt are one transaction. Failure of any
part rolls back the complete operation, including already flushed balances.

## Hidden gap fields and recovery

A group form contains its disclosed values, which may differ from private source
fields changed while access was closed. Edits apply only fields changed relative
to the disclosed base. They preserve private fields the group did not change.
The projection uses source field deltas, so hidden gap values are not copied into
the group response or journal by an unrelated public edit.

Migration V32 captures complete private source entry state on *new* deletions.
This supports a group edit defeating a concurrent deletion without reconstructing
private source fields from an incomplete group projection. The original author
and recording metadata are restored. Recovery also supplies the previous private
state to projection rebuilding, preventing hidden gap values from appearing as
newly public fields merely because the source row was reinserted.

Existing incomplete tombstones are not filled with invented data. If a complete
source snapshot is unavailable, the group API returns 410 rather than recreating
unknown private fields. The personal owner's existing full-state recovery protocol
remains separate. Missing original category dependencies also fail safely.

## Journal and remaining integration

Actions performed through these new routes append filtered before/after states
and the acting user's name to the selected group's financial journal. They do
not store balances. Source changes also flow through the existing disclosure
projection into other eligible groups. A complete public audit feed for *all*
private-origin events across all shares is still a separate integration task;
this patch does not claim that broader history feed is complete.

No mobile screens, queue changes, subscriptions, cross-budget transfer model or
cross-budget entry moves are included. Run backend checks with Docker available:

```bash
./mvnw test
```
