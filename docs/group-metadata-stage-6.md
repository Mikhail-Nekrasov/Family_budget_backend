# Group category and account metadata: stage 6

Apply after `backend-group-deletion-recovery-v5.patch`. Flyway V29 adds shared appearance, default-category language overrides, and metadata history. The mobile client is unchanged.

## Category management

Owners and administrators can create, rename, change appearance, and delete unused group categories. Ordinary members can read the group catalog and metadata history. Used categories cannot be deleted. Category archival is not introduced. Type is selected at creation and is not changed by the rename API, consistent with the private category API.

Custom categories have one shared name across languages. Default categories retain their stable default key and canonical seed name. A rename changes only the override for the selected language. Clients resolve the display name from `nameOverrides[language]`, then their existing default-key translation. Other languages retain their own override or standard translation. Custom category names are never automatically translated.

Default rename requests require a lowercase primary language code, such as `en`, `ru`, `fi`, `fr`, `es`, or `vi`. Setting `name` to null removes only that language's override. Custom names must be nonblank; their language field does not create translations.

## Shared appearance

Category and group-owned account states include `color`. Category states also include `iconKey` and `nameOverrides`. These values belong to the group, not the user who created the entity. Account icons continue to use the existing account icon field. Personal appearance, order, and hidden preferences remain unchanged.

Appearance requests replace the color/icon pair. Colors are uppercase `#RRGGBB` values; null resets the color override. Icon keys contain 1–64 letters, digits, underscores, or hyphens. A null category icon restores the default fallback; a null account icon resets it to `cash`. Send the current value for an appearance property that should be retained.

Name and appearance updates share the entity's version. Concurrent changes therefore cannot silently overwrite one another. Stale versions return the existing `GROUP_VERSION_CONFLICT` response with the current state.

## Endpoints

All paths start with `/api/groups/{groupId}`. Writes require authentication, CSRF, a current owner/admin membership, and a client-generated command UUID.

| Method | Path | Request |
| --- | --- | --- |
| POST | `/owned-categories/commands/{commandId}` | `CategoryCreate` |
| PUT | `/owned-categories/{id}/commands/{commandId}` | `CategoryRename` |
| PUT | `/owned-categories/{id}/appearance/commands/{commandId}` | `Appearance` |
| POST | `/owned-categories/{id}/delete/commands/{commandId}` | Existing `DeleteWrite` |
| PUT | `/owned-accounts/{id}/appearance/commands/{commandId}` | `Appearance` |
| GET | `/metadata-history?page=0&size=20` | Paginated metadata events |

The existing `/owned-categories` and `/owned-accounts` reads expose the additional shared fields.

### Create a custom category

```json
{
  "syncId": "CLIENT_GENERATED_UUID",
  "name": "Pets",
  "type": "EXPENSE",
  "color": "#AABBCC",
  "iconKey": "paw"
}
```

### Rename

```json
{"expectedVersion": 0, "name": "My groceries", "language": "en"}
```

For a custom category, the name applies to every language. For a default category, it affects only the specified language. Use `name: null` with a default category to reset that language.

### Appearance

```json
{"expectedVersion": 1, "color": "#112233", "iconKey": "cart"}
```

The existing account settings, archive/unarchive, balance correction, and deletion endpoints remain available. Request records used by those existing commands have not gained fields, preserving their idempotent request hashes.

## Edit/delete conflicts

A stale account/category deletion preserves a newer version and returns `deleted: false` with the current server state. Deleting an already deleted entity acknowledges the saved deletion without restoring it.

Renaming or changing appearance after deletion restores the original ID/sync ID and saved metadata, then applies the edit. Existing account settings, explicit archive/unarchive, and balance correction commands can likewise restore a deleted account. Exact saved-version matching is required; when a newer edit preceded deletion, the response contains `serverDeleted: true` and the saved newer state for comparison.

Account opening balance and currency remain protected after financial activity. An explicit unarchive request can restore an archived account and unarchive it; ordinary edits and financial operations do not silently unarchive it. Recovery retains shared colors, icons, category language overrides, and active-membership permission rules. A new create command cannot reuse a deleted category's sync ID.

Financial dependency restoration also records the actor and restored metadata in the metadata journal. These records commit or roll back with the financial operation. Missing legacy dependency snapshots are still not invented.

## History and deletion policy

The shared journal distinguishes financial events from metadata events. Existing financial history remains classified as financial. `/financial-history` returns financial events; `/metadata-history` returns settings and appearance changes. Both contain the actor, server event time, and before/after values.

Metadata-only actions do not freeze opening balance/currency and do not make a never-used group undeletable. Deleting such a group removes its configuration history and recovery snapshots. While a group exists, journal updates and direct journal deletion are rejected. A PostgreSQL group-deletion guard prevents deletion of a group with financial history, including after all current financial operations have been deleted. This preserves financial history despite the journal's group cascade used for never-used groups.

Permissions and writes are serialized under the existing group lock and command transaction. Lost-response retries do not duplicate entities or journal events. A journal failure rolls back restored metadata, permissions, and command receipts.

## Verification

The API scenarios cover manager/member boundaries, custom and default names, language-specific reset, shared appearance, validation, used-category deletion protection, current/deleted version conflicts, group isolation, CSRF, metadata history, and recovery of appearance and names through financial dependencies.

Committed-transaction scenarios cover concurrent rename/delete convergence, concurrent account metadata edits, and rollback when metadata history fails. The V28-to-V29 migration test verifies unchanged private data/payloads, default initialization, legacy snapshots, journal classification/immutability, and deletion rules for financially used and never-used groups.

The validation environment provisions PostgreSQL directly only in a separate test-configuration copy. Delivered tests retain Testcontainers and identical production code/test assertions.

## Remaining group work

Personal-account sharing intervals and retained snapshots, event-time disclosure, private/group moves, ownership transfer, group archival, subscription enforcement, personal-budget inclusion with deduplication, and mobile integration remain subsequent stages. Premium appearance entitlement checks are part of the subscription stage.
