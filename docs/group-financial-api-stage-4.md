# Group-owned financial API: stage 4

Apply after `backend-group-operation-permissions-v3.patch`. Flyway V27 introduces explicitly group-owned entries and transfers, a separate opening balance for group accounts, and an append-only financial journal. This is an intermediate backend stage; the mobile client is unchanged.

## Ownership and access

A group entry belongs to the group, with no personal owner in `entry.user_id`. Its author is the authenticated creator and remains unchanged when another authorized member edits it. Transfers also have an explicit group association. PostgreSQL rejects references crossing private and group budgets or different groups. Private queries, synchronization payloads, and MVC ownership checks exclude these group records.

This API accepts only accounts owned by the selected group. Personal accounts shared with a group are intentionally outside these routes until sharing periods, disclosure rules, retained snapshots, and late event handling are implemented. The permission component from stage 3 still provides the two independent own/other operation flags. A management role does not automatically grant the ability to edit somebody else's operations.

All writes lock the group row for the duration of the request transaction, then check current membership and permissions. This is not a lock held while a user edits a form. Departed members cannot read group data or replay earlier commands. Their operations, authorship, and journal entries remain visible to current members.

## Endpoints

All paths below start with `/api/groups/{groupId}` and require authentication. Writes require CSRF protection.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/owned-accounts` | List group-owned accounts |
| GET | `/owned-categories` | Read the group's category catalog, including its 38 defaults |
| GET | `/entries` | Paginated group income and expenses |
| GET | `/transfers` | Paginated group transfers |
| GET | `/financial-history` | Paginated financial journal |
| POST | `/owned-accounts/commands/{commandId}` | Create a group-owned account; owner/admin only |
| PUT | `/owned-accounts/{id}/commands/{commandId}` | Edit account settings; owner/admin only |
| POST | `/owned-accounts/{id}/archive/commands/{commandId}` | Archive or restore an account; owner/admin only |
| POST | `/owned-accounts/{id}/delete/commands/{commandId}` | Delete an account with no current operations; owner/admin only |
| POST | `/owned-accounts/{id}/balance/commands/{commandId}` | Correct the current balance with a reason; owner/admin only |
| POST | `/entries/commands/{commandId}` | Create income or expense |
| PUT | `/entries/{id}/commands/{commandId}` | Edit an entry or move it within the group |
| POST | `/entries/{id}/delete/commands/{commandId}` | Delete an entry |
| POST | `/transfers/commands/{commandId}` | Create a transfer |
| PUT | `/transfers/{id}/commands/{commandId}` | Edit a transfer |
| POST | `/transfers/{id}/delete/commands/{commandId}` | Delete a transfer |

Pagination uses `page=0` and `size=20` by default, with a maximum size of 100. Requests use the nested records in `GroupFinanceDtos`.

### Account request

```json
{
  "syncId": "CLIENT_GENERATED_UUID",
  "name": "Family cash",
  "openingBalance": 100,
  "currencyCode": "EUR",
  "description": "",
  "iconKey": "cash"
}
```

Creation requires a new sync ID and no expected version. Updates require `expectedVersion`; `syncId` may be omitted and cannot be changed. Before financial activity, currency and opening balance can be edited. After activity, omit `openingBalance` and retain the currency. Opening balance remains stored independently of the changing current balance, including after corrections and deletion of operations. Currencies with zero to two fractional digits are supported, consistently with the private budget.

Archive requests contain `expectedVersion` and `archived`. Archived accounts reject financial changes until restored. Account deletion requires no current entries or transfers; historical journal snapshots remain even if the empty account is deleted.

Balance corrections contain `expectedVersion`, `balance`, and a nonblank `reason`. They are financial journal events, not income or expenses, and preserve the original opening balance.

### Entry request

```json
{
  "syncId": "CLIENT_GENERATED_UUID",
  "title": "Groceries",
  "type": "EXPENSE",
  "amount": 12.50,
  "dateTime": "2026-12-03T12:00:00",
  "description": "",
  "accountId": 10,
  "categoryId": 20
}
```

Use `INCOME` with a matching income category for an income. Updates add `expectedVersion`; sync ID is optional and immutable. Creation requires the own-operations flag. Editing/deletion checks the persisted author to select the own/other flag. A move requires edit rights on both accounts, the same currency, and a matching target group category. The author and first server recording time remain unchanged.

### Transfer request

```json
{
  "syncId": "CLIENT_GENERATED_UUID",
  "fromAccountId": 10,
  "toAccountId": 11,
  "amount": 20.25,
  "targetAmount": 3000,
  "dateTime": "2026-12-03T12:00:00",
  "description": "EUR to JPY"
}
```

For different currencies, the target amount is required. For the same currency, it can be omitted and must equal the source amount when supplied. Creation requires own-operation permission on both accounts. Modification/deletion requires the appropriate author-based permission at both existing endpoints; changing endpoints also checks both new accounts. Old effects are reversed before the edited effects are applied, in one transaction.

Delete requests contain only `expectedVersion`.

## Versions, idempotency, and transactions

Every write has a client-generated UUID `commandId`. Persist the request and its ID until its outcome is known. The existing command store keeps the result for that user and exact request. Identical retries return the previous status and response without repeating balance changes or journal events. Reusing the ID for another request returns 409. Command hashing uses a record with stable field order, including group ID and target ID, rather than a map with runtime-dependent iteration order.

Current membership is checked before command replay. A replay of an already committed operation is a read of its earlier result, not a new financial action. Its returned balances/versions may be older than later operations; clients must not overwrite newer cached versions with them.

Updates and deletes require the last observed entity version. A stale version returns 409 with `code: GROUP_VERSION_CONFLICT` and `serverVersion` containing the current record. No rejected mutation changes a balance or adds a journal event. Entry/transfer results contain the operation and changed account balances with their versions.

The operation, all affected balances, journal entry, and command receipt commit or roll back together. The journal stores actor identity/name, server event time, action, and before/after snapshots. PostgreSQL rejects updates and deletions of journal events. Group deletion is rejected after financial history exists, including when all current operations have subsequently been deleted. A group that never had financial activity may be deleted along with its unused owned accounts.

## Verification

- API scenarios cover account management, creation/edit/move/delete, income, currency precision, cross-currency transfers, author preservation, own/other rights, archival, corrections, version conflicts, retries, membership departure, budget isolation, deletion rules, CSRF, and pagination.
- Separate committed-transaction tests run concurrent duplicate commands and concurrent edits. A simulated journal failure verifies rollback after the operation and balances have already been flushed.
- A V26-to-V27 migration test verifies unchanged private data/payloads, group scope constraints, isolated group records, journal immutability, and history retention.
- Historical V24-to-V25 and V25-to-V26 migration tests now pin their intended target versions. The current migration has its own upgrade test.
- In this development environment only, the validation copy provisions PostgreSQL directly. The delivered tests retain Testcontainers and identical production code/test assertions.

## Remaining work before the group feature is complete

The mobile integration, group category management and appearance, personal-account sharing periods and historical snapshots, event-time disclosure, private/group moves, ownership transfer, group archival, and subscription enforcement are not implemented here.

Automatic edit-versus-delete recovery for group records is also still pending: this intermediate API returns 404 when an update targets an already deleted record. It does not replace the agreed final rule that changes take precedence over deletion. Recreating a deleted group entry or transfer under a new command with its old sync ID is blocked by the journal. Recovering a concurrently deleted operation and its dependencies needs a dedicated versioned restoration path before mobile group editing is enabled.

The existing legacy personal-account sharing reads are unchanged and must not be interpreted as the final disclosure/snapshot implementation. This patch is a tested group-owned financial core, not a claim that the full agreed group model is ready for release.
