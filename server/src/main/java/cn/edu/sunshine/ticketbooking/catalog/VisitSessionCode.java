package cn.edu.sunshine.ticketbooking.catalog;

import java.util.regex.Pattern;

public final class VisitSessionCode {

    private static final Pattern FORMAT = Pattern.compile("[A-Z0-9][A-Z0-9-]{0,31}");

    private VisitSessionCode() { }

    public static boolean isValid(String code) {
        return code != null && FORMAT.matcher(code).matches();
    }

    static void requireValid(String code) {
        if (!isValid(code)) {
            throw new IllegalArgumentException("场次编号格式无效");
        }
    }
}
