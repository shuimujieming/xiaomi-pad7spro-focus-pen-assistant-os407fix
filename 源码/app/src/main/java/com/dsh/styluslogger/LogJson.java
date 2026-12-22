package com.dsh.styluslogger;

final class LogJson {
    private LogJson() {}

    static String quote(String value) {
        if (value == null) return "null";
        StringBuilder out = new StringBuilder(value.length() + 16);
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                default:
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        out.append('"');
        return out.toString();
    }

    static String num(float value) {
        if (Float.isNaN(value) || Float.isInfinite(value)) return "null";
        return Float.toString(value);
    }

    static String num(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return "null";
        return Double.toString(value);
    }

    static String axisName(int axis) {
        try {
            return android.view.MotionEvent.axisToString(axis);
        } catch (Throwable ignored) {
            return Integer.toString(axis);
        }
    }
}
