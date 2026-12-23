package fi.haagahelia.accounting.service;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class BrandedMailTest {
    @Test void sixLanguagesAndAllPurposes() {
        for (String lang : List.of("en","ru","es","fr","vi","fi")) {
            var welcome = BrandedMail.welcome(lang);
            assertTrue(welcome.html().contains("https://pandabudget.app/features"));
            assertTrue(welcome.body().contains("https://pandabudget.app/features"));
            assertTrue(welcome.html().contains("graph.png"));
            for (String purpose : List.of("registration","email","newEmail","password","reset","delete")) {
                var message = BrandedMail.code(lang,purpose,"004201");
                assertTrue(message.html().contains("lang=\""+lang+"\""));
                assertTrue(message.html().contains("004201"));
                assertTrue(message.body().contains("004201"));
                assertFalse(message.subject().contains("004201"));
                assertTrue(message.html().contains(switch(purpose) {
                    case "registration" -> "graph.png";
                    case "delete" -> "intro.png";
                    default -> "laptop.png";
                }));
            }
            for (var event : SecurityMail.Event.values()) {
                var msg = BrandedMail.event(lang,event,"<b>unsafe</b>");
                assertTrue(msg.html().contains("&lt;b&gt;unsafe&lt;/b&gt;"));
                assertTrue(msg.html().contains(event == SecurityMail.Event.DELETE ? "deleted.png" : "laptop.png"));
            }
        }
    }
}
