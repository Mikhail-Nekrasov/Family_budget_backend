# Group membership: stage 2

Apply this change after `backend-group-foundation-v1.patch`.

## Implemented behavior

- The group owner can assign or revoke the `ADMIN` membership role.
- Owners and administrators can invite registered users and remove ordinary members.
- Only the owner can remove an administrator. The owner cannot be removed or have their membership role changed.
- Ordinary members cannot manage membership. An administrator can leave voluntarily.
- Group administrators have no additional authority over personal accounts, financial operations, other groups, or application-wide user roles.
- An invitation still requires acceptance and creates an ordinary membership, not administrator access.

## API

`PUT /api/groups/{groupId}/members/{userId}/role`

```json
{"role": "ADMIN"}
```

Use `MEMBER` to revoke administrator status. A successful request returns 204, including a repeated assignment of the same role. The request requires authentication and CSRF protection. Only an existing member can be assigned a role; this endpoint cannot add users to a group. Invalid or missing roles return 400, an unauthorized actor returns 403, a missing member returns 404, and changing the owner's role returns 409.

`GET /api/groups/{id}/members` includes the additive `role` field (`MEMBER` or `ADMIN`) alongside the existing `owner` flag. Ownership is derived from the group's owner, separately from membership role. A membership with `owner: true` remains the owner even when its stored role is `MEMBER`.

## Transaction ordering

Membership mutations lock the group row before checking current membership and role. Role changes, invitations, acceptance, departure, removal, and deletion use the same group lock. An invitation operation locks the group before its invitation row. This serializes changes within one group while allowing unrelated groups to proceed independently.

If demotion commits first, a waiting invitation request rechecks membership and fails with 403. If an invitation completes before demotion acquires the lock, it remains a valid earlier invitation. This stage does not revoke already issued invitations when their sender is later demoted.

## Verification

The API tests cover promotion/demotion, idempotency, invalid input, CSRF, owner protection, administrator invitation/removal, departure, and loss of management access. The PostgreSQL concurrency test uses separate transactions to verify that an invitation waits for an uncommitted demotion and checks the committed role afterwards.

In the development environment, PostgreSQL test provisioning is substituted only in a separate validation copy of `PostgresTestConfig`. The delivered test configuration continues to use Testcontainers. Production sources and test assertions are identical in both copies.

## Following stages

Per-account own/other operation permissions, immutable operation authorship, context-bound financial APIs, sharing periods and retained snapshots, the audit journal, group lifecycle, and subscription enforcement remain separate work. The existing financial authorization model is unchanged by this patch. Roles are membership-management roles, not a financial permission implementation. No new migration is needed; stage 1 already added the membership role column.
