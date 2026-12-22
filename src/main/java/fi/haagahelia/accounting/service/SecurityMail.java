package fi.haagahelia.accounting.service;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

public final class SecurityMail {
    private SecurityMail() {}
    public enum Event { PASSWORD, RESET, OLD_EMAIL, NEW_EMAIL, LINK, UNLINK, DELETE, DEVICE }
    public record Message(String subject, String body) {
        @Override public String toString() { return "Family Budget message"; }
    }
    private static String header(String name) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)
            return attributes.getRequest().getHeader(name);
        return null;
    }
    public static String language(String value) {
        return value != null && value.matches("en|fi|ru|es|fr|vi") ? value : "en";
    }
    public static String current() { return language(header("X-App-Language")); }
    static UUID installation() {
        String id = header("X-Installation-Id");
        if (id == null) return null;
        try { return UUID.fromString(id); } catch (IllegalArgumentException ignored) { return null; }
    }
    private static ResourceBundle copy(String lang) {
        return ResourceBundle.getBundle("securitymail",Locale.forLanguageTag(language(lang)),
            ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES));
    }
    static Message code(String code) {
        var words = copy(current());
        return new Message(words.getString("codeTitle"),words.getString("code").formatted(code));
    }
    public static Message change(Event event, String destination) {
        var words = copy(current());
        String body = words.getString(event.name());
        if (event == Event.OLD_EMAIL) {
            int at = destination.lastIndexOf('@');
            String masked = at < 1 ? "***" : destination.substring(0,Math.min(2,at-1))+"***"+destination.substring(at);
            body = body.formatted(masked);
        }
        return new Message(words.getString("title"),body);
    }
    static Message device(String lang,String name,Instant now) {
        var words = copy(lang);
        String model = name != null && name.matches("[a-zA-Z0-9 ()_+,-]{1,100}") ? name : "Mobile";
        ZoneOffset offset = ZoneOffset.UTC;
        try {
            int minutes = Integer.parseInt(header("X-UTC-Offset-Minutes"));
            if (minutes >= -720 && minutes <= 840) offset = ZoneOffset.ofTotalSeconds(minutes*60);
        } catch (NumberFormatException ignored) { /* Default to UTC. */ }
        String time = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm 'UTC'xxx",Locale.ROOT).withZone(offset).format(now);
        return new Message(words.getString("deviceTitle"),words.getString("DEVICE").formatted(model,time));
    }
}
