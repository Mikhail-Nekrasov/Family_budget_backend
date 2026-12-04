package fi.haagahelia.accounting.postgres;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.model.*;
import fi.haagahelia.accounting.repository.*;
import fi.haagahelia.accounting.service.GroupService;

@SpringBootTest
@ActiveProfiles("postgres-test")
@Import(PostgresTestConfig.class)
class PostgresGroupRoleConcurrencyTest {
    @Autowired private TransactionTemplate transactions;
    @Autowired private GroupService groups;
    @Autowired private UserRepository users;
    @Autowired private GroupMembershipRepository memberships;
    @Autowired private GroupInvitationRepository invitations;

    @Test
    void invitationWaitsForConcurrentDemotionAndRechecksTheCommittedRole() throws Exception {
        String suffix = UUID.randomUUID().toString();
        User owner = createUser("owner_" + suffix);
        User admin = createUser("admin_" + suffix);
        User recipient = createUser("recipient_" + suffix);
        Long groupId = groups.createGroup("Concurrent roles", owner).id();
        transactions.executeWithoutResult(status -> {
            BudgetGroup group = memberships.findByGroup_IdAndUser(groupId, owner).orElseThrow().getGroup();
            GroupMembership membership = new GroupMembership(group, admin);
            membership.setRole(GroupMemberRole.ADMIN);
            memberships.saveAndFlush(membership);
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch demotionApplied = new CountDownLatch(1);
        CountDownLatch commitDemotion = new CountDownLatch(1);
        CountDownLatch invitationStarted = new CountDownLatch(1);
        try {
            Future<?> demotion = executor.submit(() -> transactions.executeWithoutResult(status -> {
                groups.setMemberRole(groupId, admin.getId(), GroupMemberRole.MEMBER, owner);
                memberships.flush();
                demotionApplied.countDown();
                await(commitDemotion);
            }));
            assertTrue(demotionApplied.await(10, TimeUnit.SECONDS));
            Future<ResponseStatusException> invitation = executor.submit(() -> {
                invitationStarted.countDown();
                return assertThrows(ResponseStatusException.class,
                    () -> groups.inviteUser(groupId, recipient.getUsername(), admin));
            });
            assertTrue(invitationStarted.await(10, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> invitation.get(200, TimeUnit.MILLISECONDS));
            commitDemotion.countDown();
            demotion.get(10, TimeUnit.SECONDS);
            assertEquals(HttpStatus.FORBIDDEN, invitation.get(10, TimeUnit.SECONDS).getStatusCode());
            assertFalse(invitations.existsByGroup_IdAndInvitedUser(groupId, recipient));
        } finally {
            commitDemotion.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS));
            groups.deleteGroup(groupId, owner);
            transactions.executeWithoutResult(status -> {
                users.deleteById(recipient.getId());
                users.deleteById(admin.getId());
                users.deleteById(owner.getId());
            });
        }
    }

    private User createUser(String name) {
        return transactions.execute(status -> {
            User user = new User();
            user.setUsername(name);
            user.setPassword("unused");
            user.setRoles(Set.of());
            return users.saveAndFlush(user);
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out waiting for transaction release");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }
}
