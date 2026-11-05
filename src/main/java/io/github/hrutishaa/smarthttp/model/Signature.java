package io.github.hrutishaa.smarthttp.model;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The {@code Name <email> epoch tz} identity stored on a commit. */
public record Signature(String name, String email, long epochSeconds, String zone) {
    private static final Pattern AUTHOR = Pattern.compile("^(?<name>.+) <(?<email>[^>]+)>$");

    public Signature {
        if (name.isBlank() || name.indexOf('<') >= 0 || name.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("invalid name");
        }
        if (email.isBlank() || email.indexOf('>') >= 0 || email.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("invalid email");
        }
        if (!zone.matches("[+-]\\d{4}")) {
            throw new IllegalArgumentException("timezone must look like +0000");
        }
    }

    public static Signature parseIdentity(String nameAndEmail, long epochSeconds, String zone) {
        Matcher matcher = AUTHOR.matcher(nameAndEmail.trim());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("author must look like Name <email>");
        }
        return new Signature(matcher.group("name").trim(), matcher.group("email"), epochSeconds, zone);
    }

    public String format() {
        return name + " <" + email + "> " + epochSeconds + " " + zone;
    }
}
