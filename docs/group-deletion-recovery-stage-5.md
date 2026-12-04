# Group financial deletion conflicts: stage 5

Apply after `backend-group-financial-api-v4.patch`. Flyway V28 retains deletion snapshots for group-owned accounts, categories, entries, and transfers. The mobile client and private synchronization API are unchanged.

## Change takes precedence over a competing deletion

The existing group entry/transfer update and delete endpoints now converge in both request orders:

| Request order | Result |
| --- | --- |
| An edit commits, then a deletion based on the previous version arrives | The updated record remains. The deletion is acknowledged as prevented. |
| A deletion commits, then an edit based on that deleted version arrives | The edit restores the record under the original ID and sync ID. |
| A newer edit existed before deletion, but an edit based on an older version arrives | 409 with the newer saved server state; comparison is required. |
| Two edits arrive after the same deletion | The first restores the record; the second encounters the normal version conflict. |
| A new command repeats deletion of an already deleted record | Acknowledgement only; dependencies and balances are not restored. |

A successful stale-delete response contains an operation shaped like this:

```json
{
  "id": 10,
  "version": 2,
  "deleted": false,
  "reason": "CHANGED_SINCE_DELETE_BASE",
  "serverVersion": {"id": 10, "version": 2}
}
```

The full `serverVersion` is the current entry or transfer. Clients must clear the pending deletion and retain that version. A deletion based on a future or missing version is not accepted. Writes still require current membership and the appropriate own/other permission; a stale deletion does not bypass permission checks.

An update conflicting with a newer version that has since been deleted returns the existing `GROUP_VERSION_CONFLICT` code with `serverDeleted: true` and the last saved server state in `serverVersion`. Normal live-record version conflicts include `serverDeleted: false`. A client can compare or merge the local draft against that state, then send the selected result using its version to restore it. Delaying the decision does not change server data.

## Restoration and money

Restoration uses trusted server snapshots, not ownership or metadata supplied by the client. The original server ID, sync ID, author, first server recording time, and group ownership are retained. The actor restoring an entry becomes its last editor; the journal identifies the actor restoring either kind of operation.

Deletion already reversed the original financial effect. Restoration applies only the edited effect, without reversing or reapplying the old one a second time. This also applies when an entry changes accounts or a transfer changes endpoints. The existing permission and currency checks still apply to the original and selected accounts.

A restoration always advances the operation version, including when its content equals the saved pre-deletion state. Repeated delete/restore cycles remain monotonic. `ENTRY_RESTORE` and `TRANSFER_RESTORE` journal events preserve the original deletion events and record the actor and before/after states. Repeating the same command returns the earlier result without another balance change or journal event.

The existing group lock and command transaction cover dependency restoration, operation restoration, all balance changes, journal writes, and the command receipt. Any failure rolls all of them back together.

## Deleted dependencies

An entry or transfer can restore its deleted group-owned accounts and categories from saved snapshots. A newly created operation referencing a deleted dependency can also restore it. Account recovery keeps the last saved balance, original opening balance, currency, icon, description, archive status, ID, and sync ID. Existing accounts, current balance corrections, and current permission settings are not overwritten.

The account snapshot captures explicit operation permissions before deletion cascades remove their rows. They are restored only for the same still-active membership IDs. A user who left and rejoined has a new membership and receives the ordinary group defaults, not grants inherited from the old membership. A revoked permission remains revoked. An archived account is not automatically unarchived; a financial request that cannot use it fails and rolls back any tentative restoration.

Account/category dependency restoration is not a new public restoration endpoint. It occurs inside a valid financial write. Independent edit-versus-delete handling for account/category settings belongs with their subsequent management work.

## Migration and retained state

V28 captures subsequent group deletions in `group_deleted_entity`. A later deletion replaces its earlier recovery snapshot, while the append-only financial journal retains all financial events. Private deletions do not enter this table. Deleting a never-used group removes its recovery snapshots without leaving orphan category snapshots.

The migration reconstructs already deleted V27 entries and transfers from their immutable deletion journal states, selecting the latest deletion and skipping live records. It does not modify those journal events or private financial rows/payloads.

Account/category deletion snapshots did not exist before V28. If one of those dependencies was already deleted without a saved snapshot, the backend reports that its saved state is unavailable. It does not invent an account balance, permission set, category key, or identity. Migration of operation history cannot reconstruct missing dependency metadata reliably.

Creating a different account with a previously deleted account's sync ID is now rejected. Recreating a deleted entry/transfer through a create command remains rejected; an edit restoration is the controlled path that preserves its original identity.

## Verification

Committed-transaction PostgreSQL scenarios cover:

- income, expense, and cross-currency transfer recovery, identities and authorship;
- stale deletion protection and already-deleted acknowledgements;
- newer edited-then-deleted server states and explicit comparison;
- concurrent edit/delete convergence and competing restoration edits;
- one or both deleted accounts, saved balances, opening balances and appearance;
- category identity/default-key restoration;
- current and saved permission restrictions, departure/rejoin, and archival;
- repeated cycles, identical-content restoration, UUID spoofing, and lost-response retries;
- rollback of restored dependencies, permissions, balances, recovery flags, and command receipts when the journal fails.

An API test verifies the deleted-server-state conflict response. A V27-to-V28 migration test verifies backfill, saved permissions, unchanged journal/private data, and unused-group cleanup.

The validation environment provisions PostgreSQL directly only in a separate copy of the test configuration. The delivered tests continue to use Testcontainers; production code and assertions are identical.

## Following stages

The group feature still needs category management/appearance, remaining account/category metadata conflict handling, personal-account sharing intervals and retained snapshots, event-time disclosure, private/group moves, ownership transfer, group archival, subscription enforcement, and mobile integration. This patch completes financial edit/delete recovery for the group-owned API rather than enabling the entire group feature in the application.
