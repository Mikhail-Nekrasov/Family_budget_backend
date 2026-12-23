package fi.haagahelia.accounting.service;

import java.util.ResourceBundle;
import org.springframework.web.util.HtmlUtils;
import static fi.haagahelia.accounting.service.SecurityMail.Message;

final class BrandedMail {
    private static final String SITE = "https://pandabudget.app";
    private static final String ART = SITE + "/images/mail/";
    private static final String TEMPLATE = load();

    private static String load() {
        try (var in = BrandedMail.class.getResourceAsStream("/family-budget-email.html")) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
    }

    private static String escape(String text) {
        return HtmlUtils.htmlEscape(text, "UTF-8").replace("\n", "<br>");
    }

    static Message code(String lang, String purpose, String digits) {
        var words = SecurityMail.copy(lang);
        String heading = words.getString(purpose + ".heading");
        String body = words.getString(purpose + ".body");
        String image = switch (purpose) {
            case "registration" -> "graph";
            case "delete" -> "intro";
            default -> "laptop";
        };
        return render(lang, heading + " · Family Budget", heading, body, image, digits,
                words.getString("warning"), false);
    }

    static Message welcome(String lang) {
        var words = SecurityMail.copy(lang);
        return render(lang,words.getString("welcome.subject"),words.getString("welcome.heading"),
                words.getString("welcome.body"),"graph",null,null,true);
    }

    static Message event(String lang, SecurityMail.Event event, String body) {
        ResourceBundle words = SecurityMail.copy(lang);
        boolean device = event == SecurityMail.Event.DEVICE;
        boolean deleted = event == SecurityMail.Event.DELETE;
        String heading = words.getString(device ? "deviceTitle" : event.name() + ".heading");
        return render(lang, device ? heading : heading + " · Family Budget",heading,body,
                deleted ? "deleted" : "laptop",null,device || deleted ? null : words.getString("alert"),false);
    }

    private static Message render(String lang,String subject,String heading,String body,String image,
                                  String code,String note,boolean welcome) {
        var words = SecurityMail.copy(lang);
        String action = "";
        String plain = body;
        if (code != null) {
            String expiry = words.getString("expiry");
            plain += "\n\n" + code + "\n" + expiry;
            action = """
                <div class="code" dir="ltr" style="background:#edf3ff;color:#2456bf;font-size:34px;font-weight:bold;letter-spacing:5px;border-radius:15px;margin:20px auto 10px;padding:12px 0">%s</div>
                <div class="muted" style="font-size:13px;color:#536078">%s</div>
                """.formatted(escape(code),escape(expiry));
        } else if (welcome) {
            String label = words.getString("features");
            plain += "\n\n" + label + "\n" + SITE + "/features";
            action = "<a href=\"" + SITE + "/features\" style=\"display:inline-block;background:#2959c7;color:#fff;" +
                    "font-weight:bold;text-decoration:none;border-radius:30px;padding:13px 23px;margin-top:20px\">" + escape(label) + "</a>";
        }
        String warning = "";
        if (note != null) {
            plain += "\n\n" + note;
            warning = "<div class=\"muted\" style=\"border-top:1px solid #dce2ed;color:#536078;font-size:13px;margin-top:19px;padding-top:16px\">" + escape(note) + "</div>";
        }
        String html = TEMPLATE.replace("{art}",ART).replace("{panda}",image).replace("{lang}",SecurityMail.language(lang))
                .replace("{title}",escape(heading)).replace("{action}",action).replace("{warning}",warning)
                .replace("{body}",escape(body));
        return new Message(subject, heading + "\n\n" + plain + "\n\n" + SITE,html);
    }
}
