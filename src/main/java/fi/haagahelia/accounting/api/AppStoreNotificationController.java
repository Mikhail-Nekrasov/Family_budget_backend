package fi.haagahelia.accounting.api;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import fi.haagahelia.accounting.service.AppStoreNotificationService;

@RestController
public class AppStoreNotificationController {
    public static final String PATH = "/api/subscriptions/apple/notifications";

    private final AppStoreNotificationService notifications;

    public AppStoreNotificationController(AppStoreNotificationService notifications) {
        this.notifications = notifications;
    }

    @PostMapping(PATH)
    public ResponseEntity<Void> receive(@RequestBody Notification notification) {
        notifications.receive(notification.signedPayload());
        return ResponseEntity.noContent().build();
    }

    public record Notification(String signedPayload) {}
}
