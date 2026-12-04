# Operation permissions and authorship: stage 3

Apply after `backend-group-membership-v2.patch`. Flyway migration V26 adds operation metadata, per-member account permissions, and PostgreSQL safeguards.

## Permission settings API

`GET /api/groups/{groupId}/accounts/{accountId}/operation-permissions`

Returns the effective flags for each current member. Only a permission manager can read these settings.

`PUT /api/groups/{groupId}/accounts/{accountId}/operation-permissions/{userId}`

```json
{"ownOperations": true, "otherOperations": false}
```

Both booleans are required. The target must already be a member. Successful updates return the effective flags; repeated assignments do not create duplicate grants. Authentication and CSRF protection are required.

| Account | Default own operations | Default other operations | Permission manager |
| --- | --- | --- | --- |
| Group-owned account | true | false | Group owner or administrator |
| Personal account shared with the group | false | false | Personal account owner only |

Own operations include creation, modification, and deletion of operations authored by the user. Other operations include modification and deletion only. They never authorize creation on behalf of another person. The personal account owner retains full authority; assigning restrictive flags to that owner returns 409. Managing a group does not bypass the account's effective financial permissions.

Grants belong to a specific membership and account. They cannot be combined across groups. Removing a member clears that membership's grants. Closing personal account sharing, including when its owner leaves, also clears grants held by the other recipients. Rejoining or reopening sharing does not recover the old grants. Group-owned account defaults still apply to a new membership.

## Authorization component

`GroupOperationPermissionService` checks creation, entry modification/deletion, and transfer creation/modification/deletion in a specified group. Modification checks load the persisted operation and its author; they do not accept an author supplied by a client. A transfer requires appropriate permissions on both accounts. Archived accounts reject group writes, including writes by the personal owner through the group context.

The checks require an existing transaction and hold the group row lock until it completes. Permission changes, membership changes, sharing changes, and subsequent financial writes can therefore use one serialization boundary. The financial write service must invoke the check inside the same transaction as the actual write. Checking permission in an earlier, independent transaction is insufficient.

## Authorship and timestamps

New entries and transfers created through the application services record `created_by` as the authenticated actor. Entry ownership (`user_id`) and the last editor remain separate concepts. Editing or moving an entry does not reassign its author.

`recorded_at` records the first server acceptance time, in UTC with microsecond precision. It is not the phone's actual creation time, the editable operation date, or a criterion for disclosure. The agreed phone-captured event times and sharing intervals are still to be implemented; an offline operation's arrival time must not replace its actual creation time.

Historical creators and recording timestamps remain null because neither the account owner nor the last editor proves who originally created a record. In the authorization component, a record with an unknown author requires the other-operations flag, except for the personal owner's overriding authority.

JPA mappings and PostgreSQL triggers protect both metadata fields from updates. Personal deletion snapshots now preserve them. Restoration reuses known original metadata and leaves historical unknown metadata unknown; the restoring actor does not become the creator. The existing private sync payload shape is unchanged.

## Intentional change to legacy writes

Private financial requests have no selected group context. `AccountAccessService.canEdit` now authorizes only the personal account owner. A historical group-wide `EDIT` grant cannot authorize a context-free entry write or transfer. Transfers through the private API require ownership of both endpoints; a read-only destination no longer authorizes a deposit.

Existing shared-entry and shared-transfer tests were updated to verify these intentionally rejected requests and unchanged balances. Personal operation and private synchronization tests remain in the full regression suite.

This patch exposes permission configuration and its transactional authorization component. It does **not** enable group financial writes in the mobile client or provide the new group financial endpoints. Those endpoints must incorporate group data ownership, audit history, version checks, and disclosure rules before they are enabled. Existing legacy shared-history reads remain unchanged and do not yet implement the agreed sharing-period snapshots. This is an intermediate backend development stage, not a finished group feature.

## Verification

New integration tests cover independent flags, owner and administrator boundaries, defaults, unknown authorship, group isolation, transfer permissions on both endpoints, archived accounts, departure/rejoin and revoke/reopen cleanup, invalid input, CSRF, private-API bypass attempts, immutable authorship, and restoration.

A V25-to-V26 migration test verifies unchanged historical financial rows and private sync payloads, unknown historical metadata, SQL-level immutability, and membership grant cleanup. The existing transfer restoration test also verifies preservation of creation metadata.

The full suite is run against PostgreSQL. In the development validation copy only, PostgreSQL is provisioned directly instead of through Testcontainers; the delivered test configuration continues to use Testcontainers. Production code and test assertions are identical.
